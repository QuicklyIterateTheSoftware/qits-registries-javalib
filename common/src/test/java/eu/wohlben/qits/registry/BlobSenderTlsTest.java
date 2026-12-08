package eu.wohlben.qits.registry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.blobstore.control.BlobStore;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import io.vertx.core.http.Http2Settings;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.net.PfxOptions;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link BlobSender} on a real Vert.x server with TLS, the way qits-artifacts serves blobs since it
 * terminates TLS itself (qits-3558).
 *
 * <p>The property: how much of a blob the server has read from the store but the client has not
 * yet received stays small, whatever the blob's size and the client's speed. That difference is
 * memory the server holds. Fast, slow and aborting clients share one event loop, as they share a
 * few on the live service, so the loop is busy encrypting while the slow clients' senders write.
 */
class BlobSenderTlsTest {

  /** Each blob. Large enough that a sender which is not held back holds far more than the bound. */
  private static final long BLOB = 256L << 20;

  /**
   * What one transfer may hold between the store and the client: the sender's window, Netty's
   * buffers and the kernel's socket buffers on both ends, with room to spare.
   */
  private static final long BOUND = 16L << 20;

  private Vertx vertx;
  private HttpServer server;
  private BlobSender sender;
  private final Map<String, Source> opened = new ConcurrentHashMap<>();
  private final AtomicInteger clientIds = new AtomicInteger();
  private final AtomicInteger sendsRunning = new AtomicInteger();

  @BeforeEach
  void start() throws Exception {
    vertx = Vertx.vertx(new VertxOptions().setEventLoopPoolSize(1).setWorkerPoolSize(32));
    sender = new BlobSender();
    sender.drainTimeout = Duration.ofSeconds(3);
    sender.blobStore =
        new BlobStore() {
          @Override
          public InputStream open(String blobId) {
            return opened.computeIfAbsent(blobId, id -> new Source(BLOB));
          }
        };
    HttpServerOptions options =
        new HttpServerOptions()
            .setSsl(true)
            .setKeyCertOptions(selfSigned())
            .setUseAlpn(true)
            .setAlpnVersions(List.of(HttpVersion.HTTP_2, HttpVersion.HTTP_1_1))
            .setSendBufferSize(64 * 1024);
    server =
        vertx
            .createHttpServer(options)
            .requestHandler(
                request -> {
                  request.response().putHeader("Content-Length", Long.toString(BLOB));
                  vertx.executeBlocking(
                      () -> {
                        sendsRunning.incrementAndGet();
                        try {
                          sender.send(request.response(), request.path().substring(1), "test blob");
                        } finally {
                          sendsRunning.decrementAndGet();
                        }
                        return null;
                      },
                      false);
                })
            .listen(0, "127.0.0.1")
            .toCompletionStage()
            .toCompletableFuture()
            .get(10, TimeUnit.SECONDS);
  }

  /** A throwaway key and certificate from the JDK's own keytool: no extra library. */
  private static PfxOptions selfSigned() throws Exception {
    Path store = Files.createTempFile("blob-sender-tls", ".p12");
    Files.delete(store);
    store.toFile().deleteOnExit();
    Process keytool =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair",
                "-alias",
                "server",
                "-keyalg",
                "EC",
                "-groupname",
                "secp256r1",
                "-dname",
                "CN=localhost",
                "-validity",
                "2",
                "-storetype",
                "PKCS12",
                "-keystore",
                store.toString(),
                "-storepass",
                "changeit",
                "-keypass",
                "changeit")
            .redirectErrorStream(true)
            .start();
    String said = new String(keytool.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertEquals(0, keytool.waitFor(), "keytool: " + said);
    return new PfxOptions().setPath(store.toString()).setPassword("changeit");
  }

  @AfterEach
  void stop() throws Exception {
    if (vertx != null) {
      vertx.close().toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }
  }

  @Test
  @DisplayName(
      "over TLS, fast, slow and aborting clients at once: a transfer holds a bounded amount, every"
          + " fast client gets the whole blob, and every send ends")
  void tlsTransfersAreBounded() throws Exception {
    SSLContext tls = SSLContext.getInstance("TLS");
    tls.init(null, new TrustManager[] {new TrustAll()}, new SecureRandom());
    int port = server.actualPort();
    busyEventLoop();

    List<Thread> clients = new ArrayList<>();
    ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
    List<Client> slow = new ArrayList<>();
    CountDownLatch stopSlow = new CountDownLatch(1);
    AtomicLong maxHeld = new AtomicLong();

    // Two fast clients read whole blobs and check every byte.
    for (int i = 0; i < 2; i++) {
      Client client = new Client(tls, port);
      clients.add(run("fast-" + i, failures, () -> client.readAll()));
    }
    // Four slow clients read about 3 MB/s, until the test stops them: that is the abort.
    for (int i = 0; i < 4; i++) {
      Client client = new Client(tls, port);
      slow.add(client);
      clients.add(run("slow-" + i, failures, () -> client.readSlowly(stopSlow)));
    }
    // Three clients take a little and hang up, again and again.
    for (int i = 0; i < 3; i++) {
      clients.add(
          run(
              "abort-" + i,
              failures,
              () -> {
                for (int round = 0; round < 5; round++) {
                  new Client(tls, port).readAndHangUp(1 << 20);
                }
              }));
    }

    long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
    while (System.nanoTime() < deadline) {
      for (Client client : slow) {
        Source source = client.source();
        if (source != null) {
          maxHeld.accumulateAndGet(source.read.get() - client.received.get(), Math::max);
        }
      }
      Thread.sleep(5);
    }
    stopSlow.countDown();
    for (Thread client : clients) {
      client.join(Duration.ofSeconds(120).toMillis());
      assertTrue(!client.isAlive(), client.getName() + " did not finish");
    }
    assertTrue(failures.isEmpty(), "clients failed: " + failures);

    assertTrue(
        maxHeld.get() < BOUND,
        "a slow client's transfer held "
            + (maxHeld.get() >> 20)
            + " MiB between the store and the client; the bound is "
            + (BOUND >> 20)
            + " MiB");

    // Every send ends once its client is gone: nothing keeps a worker or its buffers.
    long until = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (sendsRunning.get() > 0 && System.nanoTime() < until) {
      Thread.sleep(20);
    }
    assertEquals(0, sendsRunning.get(), "sends still running after every client left");
  }

  @Test
  @DisplayName(
      "over TLS and HTTP/2, slow clients on one connection: a transfer holds a bounded amount, and"
          + " every send ends when the clients go")
  void http2TransfersAreBounded() throws Exception {
    Vertx clients = Vertx.vertx(new VertxOptions().setEventLoopPoolSize(1));
    try {
      HttpClient client =
          clients.createHttpClient(
              new HttpClientOptions()
                  .setSsl(true)
                  .setTrustAll(true)
                  .setVerifyHost(false)
                  .setUseAlpn(true)
                  .setProtocolVersion(HttpVersion.HTTP_2)
                  .setHttp2MultiplexingLimit(16)
                  .setHttp2MaxPoolSize(1)
                  .setReceiveBufferSize(64 * 1024)
                  .setHttp2ConnectionWindowSize(1 << 30)
                  .setInitialSettings(new Http2Settings().setInitialWindowSize(4 << 20)));
      int port = server.actualPort();
      busyEventLoop();
      List<String> ids = new ArrayList<>();
      Map<String, AtomicLong> received = new ConcurrentHashMap<>();
      for (int i = 0; i < 4; i++) {
        String id = "h2-" + i;
        ids.add(id);
        AtomicLong got = new AtomicLong();
        received.put(id, got);
        client
            .request(io.vertx.core.http.HttpMethod.GET, port, "127.0.0.1", "/" + id)
            .compose(request -> request.send())
            .onSuccess(
                response -> {
                  response.pause();
                  response.handler(buffer -> got.addAndGet(buffer.length()));
                  // About 3 MB/s: 16 KiB every 5 ms, as the slow socket clients read.
                  clients.setPeriodic(5, t -> response.fetch(1));
                });
      }
      long maxHeld = 0;
      long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
      while (System.nanoTime() < deadline) {
        for (String id : ids) {
          Source source = opened.get(id);
          if (source != null) {
            maxHeld = Math.max(maxHeld, source.read.get() - received.get(id).get());
          }
        }
        Thread.sleep(5);
      }
      for (String id : ids) {
        assertTrue(received.get(id).get() > 0, id + " received nothing");
      }
      assertTrue(
          maxHeld < BOUND,
          "a slow HTTP/2 client's transfer held "
              + (maxHeld >> 20)
              + " MiB between the store and the client; the bound is "
              + (BOUND >> 20)
              + " MiB");
    } finally {
      clients.close().toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }
    long until = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (sendsRunning.get() > 0 && System.nanoTime() < until) {
      Thread.sleep(20);
    }
    assertEquals(0, sendsRunning.get(), "sends still running after every client left");
  }

  /**
   * Keeps the one event loop busy most of the time, as encryption for many connections does on the
   * live service (the native image encrypts more slowly than the JVM, and its collector stops
   * everything). A write a worker hands to a busy loop waits in the loop's task queue, where the
   * channel's writability does not see it.
   */
  private void busyEventLoop() {
    vertx.setPeriodic(
        20,
        id -> {
          long until = System.nanoTime() + Duration.ofMillis(15).toNanos();
          while (System.nanoTime() < until) {
            Thread.onSpinWait();
          }
        });
  }

  private static Thread run(String name, ConcurrentLinkedQueue<Throwable> failures, Body body) {
    Thread thread =
        new Thread(
            () -> {
              try {
                body.run();
              } catch (Throwable t) {
                failures.add(new AssertionError(name + ": " + t, t));
              }
            },
            name);
    thread.start();
    return thread;
  }

  private interface Body {
    void run() throws Exception;
  }

  /** Byte {@code i} of every blob. */
  private static byte at(long i) {
    return (byte) (i % 251);
  }

  /** A blob the store would answer at once: no I/O, any size, no memory. */
  private static final class Source extends InputStream {

    private final long size;
    final AtomicLong read = new AtomicLong();

    Source(long size) {
      this.size = size;
    }

    @Override
    public int read() {
      byte[] one = new byte[1];
      return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public int read(byte[] buffer, int off, int len) {
      long position = read.get();
      if (position >= size) {
        return -1;
      }
      int taken = (int) Math.min(len, size - position);
      for (int i = 0; i < taken; i++) {
        buffer[off + i] = at(position + i);
      }
      read.addAndGet(taken);
      return taken;
    }
  }

  /** One HTTP/1.1 GET over TLS on a socket with a small receive buffer. */
  private final class Client {

    private final SSLSocket socket;
    private final String id = "c" + clientIds.incrementAndGet();
    final AtomicLong received = new AtomicLong();

    Client(SSLContext tls, int port) throws IOException {
      SSLSocket created = (SSLSocket) tls.getSocketFactory().createSocket();
      created.setReceiveBufferSize(64 * 1024);
      created.connect(new java.net.InetSocketAddress("127.0.0.1", port), 5000);
      created.setSoTimeout(60_000);
      this.socket = created;
    }

    Source source() {
      return opened.get(id);
    }

    private InputStream request() throws IOException {
      OutputStream out = socket.getOutputStream();
      out.write(
          ("GET /" + id + " HTTP/1.1\r\nHost: localhost\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
      out.flush();
      InputStream in = socket.getInputStream();
      StringBuilder head = new StringBuilder();
      while (!head.toString().endsWith("\r\n\r\n")) {
        int b = in.read();
        if (b < 0) {
          throw new IOException("connection ended in the head: " + head);
        }
        head.append((char) b);
      }
      assertTrue(head.toString().startsWith("HTTP/1.1 200"), head.toString());
      return in;
    }

    void readAll() throws IOException {
      try (socket) {
        InputStream in = request();
        byte[] buffer = new byte[256 * 1024];
        long position = 0;
        int n;
        while (position < BLOB && (n = in.read(buffer)) > 0) {
          for (int i = 0; i < n; i++) {
            if (buffer[i] != at(position + i)) {
              throw new IOException("byte " + (position + i) + " is wrong");
            }
          }
          position += n;
          received.set(position);
        }
        assertEquals(BLOB, position, "the whole blob arrived");
      }
    }

    void readSlowly(CountDownLatch stop) throws Exception {
      try (socket) {
        InputStream in = request();
        byte[] buffer = new byte[16 * 1024];
        while (stop.getCount() > 0) {
          int n = in.read(buffer);
          if (n < 0) {
            throw new IOException("the server ended the body after " + received.get());
          }
          received.addAndGet(n);
          Thread.sleep(5);
        }
      }
    }

    void readAndHangUp(int bytes) throws IOException {
      try (socket) {
        InputStream in = request();
        byte[] buffer = new byte[64 * 1024];
        long got = 0;
        while (got < bytes) {
          int n = in.read(buffer);
          if (n < 0) {
            throw new IOException("the server ended the body after " + got);
          }
          got += n;
        }
      }
    }
  }

  private static final class TrustAll implements X509TrustManager {
    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) {}

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) {}

    @Override
    public X509Certificate[] getAcceptedIssuers() {
      return new X509Certificate[0];
    }
  }
}
