package eu.wohlben.qits.registry;

import io.vertx.core.AsyncResult;
import io.vertx.core.Handler;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.WriteStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * {@link BlobSender}'s backpressure loop as an {@link OutputStream}, for a producer that writes
 * rather than one that is read from — a {@code JsonGenerator} streaming a document, say.
 *
 * <p>It runs on a blocking worker thread and parks that thread whenever the client is behind.
 * Small writes are gathered into chunks of {@code chunkSize}, so the write queue sees a few large
 * buffers rather than a generator's every few bytes.
 *
 * <p><b>What bounds the memory is its own count of bytes in flight</b>: bytes handed to {@code out}
 * whose write has not completed yet. A write completes when Netty has handed its bytes to the
 * socket, so this count covers every place a written chunk can wait. When it is above {@link
 * #IN_FLIGHT}, the thread parks until a write completes. {@link WriteStream#writeQueueFull()} is
 * not enough on its own (qits-3558): a write from a worker thread first waits as a task in the
 * event loop's queue, and Netty's channel writability does not count it there. Behind a busy
 * event loop (TLS for many connections, a garbage collection), a worker that only checks {@code
 * writeQueueFull()} keeps writing at the database's speed, and the queued chunks fill the heap.
 * {@code writeQueueFull()} is still respected, and a drain still wakes a parked thread.
 *
 * <p>The wait is bounded by {@code drainTimeout}: when no write completes and no drain comes for
 * that long, the client is taken to have stopped reading. A failed write wakes the wait at once.
 *
 * <p>It never ends or closes {@code out}: {@link #close()} only flushes. Ending is the caller's,
 * because only the caller knows whether what was written is the whole answer — a failed producer
 * must close the connection instead, or a truncated body would look complete. Once the connection
 * has failed, or the reader stopped for longer than {@code drainTimeout}, every write and flush
 * throws {@link BlobSender.SendAborted}.
 */
public final class BackpressuredOutputStream extends OutputStream {

  /**
   * The most bytes one transfer may have handed to {@code out} and not yet seen written: eight
   * 64 KiB chunks. Enough to keep the socket busy, and small next to a worker's other costs.
   */
  static final long IN_FLIGHT = 8L * BlobSender.READ_SIZE;

  private final WriteStream<Buffer> out;
  private final Duration drainTimeout;
  private final AtomicReference<Throwable> failure = new AtomicReference<>();
  private final AtomicLong inFlight = new AtomicLong();

  /** Counts completions, drains and failures: anything that may let a parked thread go on. */
  private final AtomicLong progress = new AtomicLong();

  private final ReentrantLock lock = new ReentrantLock();
  private final Condition moved = lock.newCondition();
  private final Handler<Void> drained = ignored -> wake();

  private final byte[] pending;
  private int count;
  private long sent;

  public BackpressuredOutputStream(WriteStream<Buffer> out, Duration drainTimeout) {
    this(out, drainTimeout, BlobSender.READ_SIZE);
  }

  BackpressuredOutputStream(WriteStream<Buffer> out, Duration drainTimeout, int chunkSize) {
    this.out = out;
    this.drainTimeout = drainTimeout;
    this.pending = new byte[chunkSize];
  }

  @Override
  public void write(int b) {
    pending[count++] = (byte) b;
    if (count == pending.length) {
      sendPending();
    }
  }

  @Override
  public void write(byte[] bytes, int offset, int length) {
    while (length > 0) {
      int taken = Math.min(length, pending.length - count);
      System.arraycopy(bytes, offset, pending, count, taken);
      count += taken;
      offset += taken;
      length -= taken;
      if (count == pending.length) {
        sendPending();
      }
    }
  }

  /** Hands whatever is gathered to {@code out}, and raises a failure that has already happened. */
  @Override
  public void flush() {
    if (count > 0) {
      sendPending();
    }
    raise();
  }

  /** Flushes. Does not end {@code out} — see the class comment. */
  @Override
  public void close() {
    flush();
  }

  /** How many bytes have been handed to {@code out}, not counting what is still gathered here. */
  public long bytesSent() {
    return sent;
  }

  /**
   * Writes {@code length} bytes of {@code chunk} as one buffer, then parks this thread while the
   * client is behind. The bytes are copied into the buffer, so the caller may reuse the array.
   */
  void writeChunk(byte[] chunk, int length) {
    raise();
    Buffer buffer = Buffer.buffer(length);
    buffer.appendBytes(chunk, 0, length);
    inFlight.addAndGet(length);
    out.write(buffer).onComplete(completed(length));
    sent += length;
    awaitRoom();
  }

  private void sendPending() {
    int length = count;
    count = 0;
    writeChunk(pending, length);
  }

  private Handler<AsyncResult<Void>> completed(int length) {
    return result -> {
      inFlight.addAndGet(-length);
      if (result.failed()) {
        failure.compareAndSet(null, result.cause());
      }
      wake();
    };
  }

  private void wake() {
    progress.incrementAndGet();
    lock.lock();
    try {
      moved.signalAll();
    } finally {
      lock.unlock();
    }
  }

  /**
   * Parks while too much is in flight, or while {@code out} says its queue is full. Every wait is
   * for progress: a completed write, a drain, or a failure. No progress for {@code drainTimeout}
   * ends the send.
   */
  private void awaitRoom() {
    out.drainHandler(drained);
    try {
      long deadline = System.nanoTime() + drainTimeout.toNanos();
      while (true) {
        long seen = progress.get();
        raise();
        // A drain handler is called on the transition, not on the state, so the state is read
        // again after the handler is installed and after every wake.
        boolean full = out.writeQueueFull();
        if (inFlight.get() <= IN_FLIGHT && !full) {
          return;
        }
        if (!awaitProgress(seen, deadline)) {
          throw new BlobSender.SendAborted("the client read nothing for " + drainTimeout, null);
        }
        if (progress.get() != seen) {
          deadline = System.nanoTime() + drainTimeout.toNanos();
        }
      }
    } finally {
      out.drainHandler(null);
    }
  }

  /** Waits until {@link #progress} moves past {@code seen}; false when the deadline passed first. */
  private boolean awaitProgress(long seen, long deadline) {
    lock.lock();
    try {
      while (progress.get() == seen) {
        long left = deadline - System.nanoTime();
        if (left <= 0) {
          return false;
        }
        moved.awaitNanos(Math.min(left, TimeUnit.SECONDS.toNanos(1)));
      }
      return true;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new BlobSender.SendAborted("interrupted waiting for the client to read", interrupted);
    } finally {
      lock.unlock();
    }
  }

  private void raise() {
    Throwable thrown = failure.get();
    if (thrown != null) {
      throw new BlobSender.SendAborted("the connection failed mid-send", thrown);
    }
  }
}
