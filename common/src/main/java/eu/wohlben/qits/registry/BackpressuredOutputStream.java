package eu.wohlben.qits.registry;

import io.vertx.core.Handler;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.WriteStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * {@link BlobSender}'s backpressure loop as an {@link OutputStream}, for a producer that writes
 * rather than one that is read from — a {@code JsonGenerator} streaming a document, say.
 *
 * <p>Same contract as the loop it came out of, and the same blocking worker thread: one {@link
 * WriteStream#writeQueueFull()} check after every write, a park on {@link WriteStream#drainHandler}
 * until the socket has moved the bytes, a park bounded by {@code drainTimeout}, and a failed write
 * waking it at once. Small writes are gathered into chunks of {@code chunkSize}, so the write queue
 * sees a few large buffers rather than a generator's every few bytes.
 *
 * <p>It never ends or closes {@code out}: {@link #close()} only flushes. Ending is the caller's,
 * because only the caller knows whether what was written is the whole answer — a failed producer
 * must close the connection instead, or a truncated body would look complete. Once the connection
 * has failed, or the reader stopped for longer than {@code drainTimeout}, every write and flush
 * throws {@link BlobSender.SendAborted}.
 */
public final class BackpressuredOutputStream extends OutputStream {

  private final WriteStream<Buffer> out;
  private final Duration drainTimeout;
  private final int chunkSize;
  private final AtomicReference<Throwable> failure = new AtomicReference<>();
  private final AtomicReference<CountDownLatch> parked = new AtomicReference<>();
  private final Handler<Throwable> died;

  private byte[] pending;
  private int count;
  private long sent;

  public BackpressuredOutputStream(WriteStream<Buffer> out, Duration drainTimeout) {
    this(out, drainTimeout, BlobSender.READ_SIZE);
  }

  BackpressuredOutputStream(WriteStream<Buffer> out, Duration drainTimeout, int chunkSize) {
    this.out = out;
    this.drainTimeout = drainTimeout;
    this.chunkSize = chunkSize;
    this.pending = new byte[chunkSize];
    this.died =
        thrown -> {
          failure.compareAndSet(null, thrown);
          CountDownLatch waiting = parked.get();
          if (waiting != null) {
            // A write that failed while this thread was parked: nothing will drain now, so end the
            // wait here instead of at the timeout.
            waiting.countDown();
          }
        };
  }

  @Override
  public void write(int b) {
    pending[count++] = (byte) b;
    if (count == chunkSize) {
      sendPending();
    }
  }

  @Override
  public void write(byte[] bytes, int offset, int length) {
    while (length > 0) {
      int taken = Math.min(length, chunkSize - count);
      System.arraycopy(bytes, offset, pending, count, taken);
      count += taken;
      offset += taken;
      length -= taken;
      if (count == chunkSize) {
        sendPending();
      }
    }
  }

  /** Hands whatever is gathered to {@code out}, and raises a failure that has already happened. */
  @Override
  public void flush() {
    if (count > 0) {
      writeChunk(Arrays.copyOf(pending, count));
      count = 0;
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
   * Writes one chunk as one buffer, parking this thread if that filled the write queue.
   *
   * <p>The array is handed over, not copied: {@link Buffer#buffer(byte[])} wraps it, so the caller
   * must not touch it again.
   */
  void writeChunk(byte[] chunk) {
    raise();
    out.write(Buffer.buffer(chunk)).onFailure(died);
    sent += chunk.length;
    if (out.writeQueueFull()) {
      awaitDrain();
    }
  }

  private void sendPending() {
    byte[] full = pending;
    pending = new byte[chunkSize];
    count = 0;
    writeChunk(full);
  }

  /** Parks until the write queue has room again. */
  private void awaitDrain() {
    CountDownLatch drained = new CountDownLatch(1);
    parked.set(drained);
    out.drainHandler(ignored -> drained.countDown());
    try {
      // Vert.x calls a drain handler on the transition, not on the state — so a queue that emptied
      // between the caller's check and the line above would never call this one. Re-reading the
      // state now that the handler is installed is what closes that window.
      if (out.writeQueueFull() && failure.get() == null && !await(drained)) {
        throw new BlobSender.SendAborted("the client read nothing for " + drainTimeout, null);
      }
    } finally {
      parked.set(null);
      out.drainHandler(null);
    }
    raise();
  }

  private boolean await(CountDownLatch drained) {
    try {
      return drained.await(drainTimeout.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new BlobSender.SendAborted("interrupted waiting for the client to read", interrupted);
    }
  }

  private void raise() {
    Throwable thrown = failure.get();
    if (thrown != null) {
      throw new BlobSender.SendAborted("the connection failed mid-send", thrown);
    }
  }
}
