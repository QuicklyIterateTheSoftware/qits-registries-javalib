package eu.wohlben.qits.npm;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.artifacts.control.NpmProxyProfile;
import eu.wohlben.qits.artifacts.control.NpmRegistryService;
import eu.wohlben.qits.blobstore.control.ArtifactRepositoryService;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The proxied packument as it is now served: streamed, chunked, and under a bound on how many are
 * in memory at once (qits-3513).
 *
 * <p>The incident behind it: the mirror's native image died when a handful of installs read vite
 * (39 MB) and typescript (16 MB) together, because every request held the document, two trees of it
 * and its re-encoding at once, with nothing limiting how many did. The bound is set to {@value
 * #LIMIT} here so eight concurrent readers of documents that size must queue, and the suite reads
 * the highest number of permits ever held to prove they did.
 */
@QuarkusTest
@TestProfile(NpmProxyPackumentStreamingTest.BoundOfTwo.class)
class NpmProxyPackumentStreamingTest {

  static final int LIMIT = 2;

  /** Large enough to be the problem: the low end of the documents that took the mirror down. */
  private static final int LARGE = 15 * 1024 * 1024;

  private static final AtomicInteger UNIQUE = new AtomicInteger();
  private static final String RUN = Long.toHexString(System.nanoTime());

  public static class BoundOfTwo implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      return Map.of(
          "qits.artifacts.npm.proxy.upstream", StubNpmRegistry.INSTANCE.baseUrl(),
          "qits.artifacts.npm.proxy.packument-concurrency", Integer.toString(LIMIT),
          // A hung-up client is noticed by its failed writes; this only bounds the worst case.
          "qits.artifacts.blob-send-drain-timeout", "PT5S");
    }
  }

  @TestHTTPResource("/")
  URL root;

  @Inject ArtifactRepositoryService repositoryService;

  @Inject NpmUpstream upstream;

  @Inject AgroalDataSource entities;

  @Inject NpmRegistryService registry;

  @BeforeEach
  void ensureRepositoryAndUpstream() throws Exception {
    repositoryService.ensure("npmjs", NpmProxyProfile.KEY);
    StubNpmRegistry.INSTANCE.reset();
    // The suite's H2 maps the LONGVARCHAR document column to VARCHAR(32600), where a consuming
    // service's postgres has `text`. Widened here so a document the size of the real ones can be
    // cached at all; the mapping itself is not what is under test.
    try (Connection connection = entities.getConnection();
        Statement statement = connection.createStatement()) {
      statement.execute(
          "ALTER TABLE npm_proxy_packument ALTER COLUMN doc SET DATA TYPE CHARACTER LARGE OBJECT");
    }
  }

  @Test
  void aGetIsChunkedJsonWithEveryTarballPointingHere() {
    TinyPackage first = TinyPackage.of(name("streamed"), "1.0.0");
    TinyPackage second = TinyPackage.of(first.name(), "1.1.0");
    StubNpmRegistry.INSTANCE.hostVersions(first.name(), first, second);

    try (NpmClient npm = client()) {
      HttpResponse<String> answered = npm.packument("npmjs", first.name());
      assertEquals(200, answered.statusCode(), answered.body());
      assertEquals(
          "application/json; charset=utf-8",
          answered.headers().firstValue("content-type").orElse(""));
      assertFalse(
          answered.headers().firstValue("content-length").isPresent(),
          "the length is not known until the rewrite is done");

      JsonNode packument = NpmClient.parse(answered.body());
      for (TinyPackage version : List.of(first, second)) {
        assertEquals(
            root + "artifacts/npm/npmjs/" + first.name() + "/-/" + version.tarballFile(),
            NpmClient.tarballUrl(packument, version.version()));
        assertEquals(
            version.integrity(),
            packument.path("versions").path(version.version()).path("dist").path("integrity").asText(),
            "upstream's integrity goes through untouched");
      }
      assertEquals("stub", packument.path("_upstream").asText());
    }
  }

  @Test
  void aHeadAnswersTheGetsHeadWithoutABody() {
    TinyPackage subject = upstream(name("headed"));

    try (NpmClient npm = client()) {
      HttpResponse<Void> head = npm.head(root + "artifacts/npm/npmjs/" + subject.name());
      assertEquals(200, head.statusCode());
      assertEquals(
          "application/json; charset=utf-8", head.headers().firstValue("content-type").orElse(""));
      assertEquals(1, StubNpmRegistry.INSTANCE.packumentRequests(), "HEAD resolves the document");
    }
  }

  @Test
  void aHeadStill404sAnd502sAsTheGetWould() {
    String array = name("array");
    StubNpmRegistry.INSTANCE.hostDocument(array, "[]".getBytes(StandardCharsets.UTF_8));

    try (NpmClient npm = client()) {
      assertEquals(
          404, npm.head(root + "artifacts/npm/npmjs/never-upstream-" + RUN).statusCode());

      assertEquals(502, npm.head(root + "artifacts/npm/npmjs/" + array).statusCode());
      HttpResponse<String> get = npm.packument("npmjs", array);
      assertEquals(502, get.statusCode());
      assertTrue(get.body().contains("not a JSON object"), get.body());
    }
  }

  @Test
  void aBodyThatIsNotJsonIsA502AndIsNotCached() {
    String broken = name("broken");
    StubNpmRegistry.INSTANCE.hostDocument(broken, "{\"versions\":{".getBytes(StandardCharsets.UTF_8));

    try (NpmClient npm = client()) {
      HttpResponse<String> answered = npm.packument("npmjs", broken);
      assertEquals(502, answered.statusCode());
      assertTrue(answered.body().contains("not JSON"), answered.body());
      // Nothing was stored, so the next request asks upstream again rather than revalidating.
      npm.packument("npmjs", broken);
      assertEquals(0, StubNpmRegistry.INSTANCE.conditionalRequests());
      assertEquals(2, StubNpmRegistry.INSTANCE.packumentRequests());
    }
  }

  @Test
  void theDistTagsOfAProxiedPackageAreUpstreams() {
    TinyPackage subject = upstream(name("tagged"));
    try (NpmClient npm = client()) {
      HttpResponse<String> answered = npm.distTags("npmjs", subject.name());
      assertEquals(200, answered.statusCode(), answered.body());
      assertEquals("{\"latest\":\"1.0.0\"}", answered.body());
    }
  }

  @Test
  void aTarballMissIsPulledThroughFromTheVersionInTheDocument() {
    TinyPackage subject = upstream(name("pulled"));
    try (NpmClient npm = client()) {
      String url = NpmClient.tarballUrl(npm.packumentJson("npmjs", subject.name()), "1.0.0");
      HttpResponse<byte[]> tarball = npm.tarball(url);
      assertEquals(200, tarball.statusCode());
      assertArrayEquals(subject.tarball(), tarball.body());
      assertEquals(1, StubNpmRegistry.INSTANCE.tarballRequests());
      assertEquals(0, upstream.permitsHeld(), "every permit is back once the requests are done");
    }
  }

  @Test
  void eightLargePackumentsReadAtOnceNeverHoldMoreThanTheBound() throws Exception {
    int readers = 8;
    List<String> names = new ArrayList<>();
    for (int i = 0; i < readers; i++) {
      String name = name("large");
      StubNpmRegistry.INSTANCE.hostDocument(name, largePackument(name));
      names.add(name);
    }
    upstream.resetPeakPermitsHeld();

    ExecutorService pool = Executors.newFixedThreadPool(readers);
    try {
      List<Future<String>> reads = new ArrayList<>();
      for (String name : names) {
        Callable<String> read =
            () -> {
              try (NpmClient npm = client()) {
                // Twice: the first is a miss through upstream, the second is served from the cache.
                HttpResponse<String> miss = npm.packument("npmjs", name);
                assertEquals(200, miss.statusCode());
                HttpResponse<String> hit = npm.packument("npmjs", name);
                assertEquals(200, hit.statusCode());
                assertEquals(miss.body(), hit.body());
                JsonNode packument = NpmClient.parse(hit.body());
                assertEquals(name, packument.path("name").asText());
                assertEquals(
                    root + "artifacts/npm/npmjs/" + name + "/-/" + name + "-1.0.0.tgz",
                    NpmClient.tarballUrl(packument, "1.0.0"));
                return name;
              }
            };
        reads.add(pool.submit(read));
      }
      for (Future<String> done : reads) {
        done.get();
      }
    } finally {
      pool.shutdownNow();
    }

    assertEquals(
        LIMIT,
        upstream.peakPermitsHeld(),
        "eight concurrent readers must have contended for, and never exceeded, " + LIMIT + " permits");
    assertEquals(0, upstream.permitsHeld());
  }

  @Test
  void aClientThatHangsUpMidDocumentGivesItsPermitBack() throws Exception {
    String name = name("abandoned");
    StubNpmRegistry.INSTANCE.hostDocument(name, largePackument(name));
    try (NpmClient npm = client()) {
      assertEquals(200, npm.packument("npmjs", name).statusCode(), "cached first");
    }

    try (Socket socket = new Socket(root.getHost(), root.getPort())) {
      OutputStream out = socket.getOutputStream();
      out.write(
          ("GET /artifacts/npm/npmjs/" + name + " HTTP/1.1\r\nHost: " + root.getAuthority()
                  + "\r\n\r\n")
              .getBytes(StandardCharsets.US_ASCII));
      out.flush();
      InputStream in = socket.getInputStream();
      byte[] some = in.readNBytes(1024);
      assertTrue(new String(some, StandardCharsets.US_ASCII).startsWith("HTTP/1.1 200"));
      assertTrue(upstream.permitsHeld() > 0, "the stream is parked on this client, permit held");
    }

    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (upstream.permitsHeld() > 0 && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
    assertEquals(0, upstream.permitsHeld(), "a hung-up client must release the worker and permit");

    // And the bound is whole again: as many concurrent reads as before still get through.
    try (NpmClient npm = client()) {
      assertEquals(200, npm.packument("npmjs", name).statusCode());
    }
  }

  @Test
  void aDocumentThatBreaksAfterTheHeadIsAResetNotACleanEnd() throws Exception {
    // A stored document is validated before it is stored, so this one is planted: well-formed for
    // a megabyte — long past the first chunk, so the 200 is already on the wire — then cut off.
    String name = name("truncated");
    String whole = new String(largePackument(name), StandardCharsets.UTF_8);
    registry.storeProxyPackument("npmjs", name, whole.substring(0, 1 << 20), null, Instant.now());

    try (NpmClient npm = client()) {
      IllegalStateException cut =
          assertThrows(IllegalStateException.class, () -> npm.packument("npmjs", name));
      assertTrue(
          cut.getCause() instanceof java.io.IOException,
          "the client must see a broken transfer, not a complete body; got " + cut.getCause());
    }
    assertEquals(0, upstream.permitsHeld());
    assertEquals(0, StubNpmRegistry.INSTANCE.packumentRequests(), "served from the planted row");
  }

  // --- plumbing ---------------------------------------------------------------------------------

  /**
   * A synthetic packument of at least {@link #LARGE} bytes — thousands of versions with a filler
   * readme each, which is what makes the real ones large — generated rather than checked in.
   */
  private static byte[] largePackument(String name) throws Exception {
    String filler = "lorem ipsum dolor sit amet ".repeat(130);
    ByteArrayOutputStream bytes = new ByteArrayOutputStream(LARGE + (1 << 20));
    try (JsonGenerator out = new JsonFactory().createGenerator(bytes)) {
      out.writeStartObject();
      out.writeStringField("_id", name);
      out.writeStringField("name", name);
      out.writeObjectFieldStart("dist-tags");
      out.writeStringField("latest", "1.0.0");
      out.writeEndObject();
      out.writeObjectFieldStart("versions");
      for (int i = 0; bytes.size() < LARGE; i++) {
        String version = "1." + i + ".0";
        out.writeObjectFieldStart(version);
        out.writeStringField("name", name);
        out.writeStringField("version", version);
        out.writeStringField("readme", filler + i);
        out.writeObjectFieldStart("dependencies");
        out.writeStringField("dist", "^" + i);
        out.writeEndObject();
        out.writeObjectFieldStart("dist");
        out.writeStringField("integrity", "sha512-" + i);
        out.writeStringField("tarball", "https://registry.npmjs.org/" + name + "/-/" + version);
        out.writeNumberField("unpackedSize", 1_000_000_000_000L + i);
        out.writeEndObject();
        out.writeEndObject();
        out.flush();
      }
      out.writeEndObject();
      out.writeEndObject();
    }
    return bytes.toByteArray();
  }

  private TinyPackage upstream(String name) {
    TinyPackage subject = TinyPackage.of(name, "1.0.0");
    StubNpmRegistry.INSTANCE.hostPackage(subject);
    return subject;
  }

  private static String name(String what) {
    return what + "-" + RUN + "-" + UNIQUE.incrementAndGet();
  }

  private NpmClient client() {
    return new NpmClient(URI.create(root.toString()));
  }
}
