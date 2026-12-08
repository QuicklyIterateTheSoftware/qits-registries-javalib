package eu.wohlben.qits.registry;

import eu.wohlben.qits.blobstore.control.BlobStore;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.streams.WriteStream;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Writes a stored blob to a Vert.x response, under the client's backpressure.
 *
 * <p>The serving half of {@link OciRequestBody}, and what replaced {@code sendFile} when blobs
 * stopped being files. {@code sendFile} handed a file region to Netty and returned, so the transfer
 * cost no thread and no heap; a blob in PostgreSQL has neither a path nor a region, and the bytes
 * have to be pulled chunk by chunk by somebody. This class is that somebody, and it is deliberately
 * the <b>calling worker thread</b>: every route that serves a blob is already a {@code
 * blockingHandler}, so the thread is there to be used and the store's reads are blocking JDBC.
 *
 * <p>That makes every such route's registration part of this class's contract: it must be an
 * <b>unordered</b> {@code blockingHandler(handler, false)}. The one-argument form is ordered, and
 * ordered tasks of one event loop run one at a time from a single queue shared by every request on
 * that loop — so a transfer parked below on a slow client would hold up every read queued behind it
 * for as long as the transfer takes, up to the drain timeout per stall (qits-1510).
 *
 * <p><b>The one thing that must not be got wrong is backpressure.</b> The database answers far
 * faster than a client on a slow link reads, so a loop that wrote without looking would queue the
 * whole blob in Netty's buffers — a gigabyte layer, in heap, per slow puller. So the thread parks
 * while more than {@link BackpressuredOutputStream#IN_FLIGHT} bytes are written but not yet on the
 * socket, counted by the writes' own completions, and while the response's write queue is full.
 * {@code writeQueueFull()} alone was not enough (qits-3558): it does not see writes still queued
 * for a busy event loop. The blob's peak cost is one read buffer plus that window, whatever the
 * blob's size and the client's speed.
 *
 * <p>Parking is what makes a dead connection matter: nothing will ever drain, so the wait is bounded
 * by {@code qits.artifacts.blob-send-drain-timeout} and a failed write wakes it at once. Either way
 * the response is closed rather than ended — the same shape {@code sendFile}'s failure handler had,
 * because the headers are long gone by then and there is no status left to send.
 *
 * <p><b>The caller owns the head.</b> Content-Type, Content-Length, ETag and cache headers are the
 * format's business, and a {@code HEAD} must end itself before calling — this class writes a body
 * unconditionally. Content-Length in particular is not optional: Vert.x refuses to write a body
 * without it unless the response was set chunked.
 */
@ApplicationScoped
public class BlobSender {

  private static final Logger LOG = Logger.getLogger(BlobSender.class);

  /**
   * How much is pulled from the store per write. Below the store's 1 MiB chunk so a write never
   * waits on two chunk queries, and far above the socket's watermark so the parking below is what
   * paces the transfer rather than the read size.
   */
  static final int READ_SIZE = 64 * 1024;

  @Inject BlobStore blobStore;

  /**
   * How long to wait for a client to read before giving up on it.
   *
   * <p>This is the ceiling on how long one slow — or vanished — puller can hold a worker thread. It
   * is a wait for the <b>next</b> drain, not for the whole transfer, so a client reading steadily
   * at any speed never meets it.
   */
  @ConfigProperty(name = "qits.artifacts.blob-send-drain-timeout", defaultValue = "PT1M")
  Duration drainTimeout;

  /**
   * Streams the blob's bytes into {@code response} and ends it.
   *
   * <p>Returns only when the client has taken every byte, or when the send was abandoned. An
   * abandoned send closes the connection and is logged with its cause: at INFO when the client
   * went away or stopped reading, which is ordinary traffic, and at WARN with the stack for any
   * other failure, so a failure on the response path is never silent (qits-3558).
   *
   * @param what how this blob is named in the log, in the caller's own terms ({@code "npm tarball
   *     left-pad@1.3.0"}), never a bare digest a reader would have to trace back
   * @throws eu.wohlben.qits.blobstore.error.NotFoundException there is no such blob — thrown before
   *     anything is written, so the caller's error handler can still answer it
   */
  public void send(HttpServerResponse response, String blobId, String what) {
    InputStream bytes = blobStore.open(blobId);
    try (bytes) {
      pump(response, bytes, drainTimeout);
      response.end();
    } catch (IOException | RuntimeException aborted) {
      logAborted(what, response.bytesWritten(), aborted);
      if (!response.ended()) {
        response.close();
      }
    }
  }

  /**
   * Logs a send that did not finish. A client that went away or stopped reading is INFO, one line
   * with the cause; anything else is WARN with the stack.
   */
  public static void logAborted(String what, long bytes, Throwable aborted) {
    if (aborted instanceof SendAborted && clientWentAway(aborted.getCause())) {
      LOG.infof(
          "%s: send aborted after %d bytes: %s%s",
          what,
          bytes,
          aborted.getMessage(),
          aborted.getCause() == null ? "" : " (" + aborted.getCause() + ")");
    } else {
      LOG.warnf(aborted, "%s: send failed after %d bytes", what, bytes);
    }
  }

  /** Whether a send's cause is the client's doing: it hung up, or it read nothing for too long. */
  private static boolean clientWentAway(Throwable cause) {
    if (cause == null) {
      return true; // the drain timeout: the client stopped reading
    }
    for (Throwable t = cause; t != null; t = t.getCause()) {
      if (t instanceof io.vertx.core.http.HttpClosedException
          || t instanceof java.nio.channels.ClosedChannelException
          || t instanceof io.vertx.core.VertxException
              && "Connection was closed".equals(t.getMessage())) {
        return true;
      }
      if (t instanceof IOException io
          && io.getMessage() != null
          && (io.getMessage().contains("Broken pipe")
              || io.getMessage().contains("Connection reset"))) {
        return true;
      }
    }
    return false;
  }

  /**
   * Writes {@code in} to {@code out}, parking this thread whenever the write queue fills.
   *
   * <p>Package-private and on {@link WriteStream} rather than on {@code HttpServerResponse}: the
   * response is one, and a stream a test can hold full at will is the only way to prove that a fast
   * source and a stopped reader do not meet in memory.
   *
   * @return how many bytes were handed to {@code out}
   * @throws SendAborted the stream failed, or the reader stopped for longer than {@code
   *     drainTimeout}
   */
  static long pump(WriteStream<Buffer> out, InputStream in, Duration drainTimeout)
      throws IOException {
    // The parking itself lives in BackpressuredOutputStream, shared with the npm packument stream.
    BackpressuredOutputStream stream = new BackpressuredOutputStream(out, drainTimeout);
    // writeChunk copies into the buffer it hands over, so one scratch array serves the whole blob.
    byte[] chunk = new byte[READ_SIZE];
    int read;
    while ((read = in.readNBytes(chunk, 0, READ_SIZE)) > 0) {
      stream.writeChunk(chunk, read);
    }
    stream.flush();
    return stream.bytesSent();
  }

  /**
   * A send that cannot finish: the connection is gone, or the client stopped reading. Public so a
   * caller streaming through {@link BackpressuredOutputStream} can tell a client that went away —
   * ordinary traffic — from a failure of its own.
   */
  public static final class SendAborted extends RuntimeException {

    SendAborted(String message, Throwable cause) {
      super(message, cause);
    }
  }
}
