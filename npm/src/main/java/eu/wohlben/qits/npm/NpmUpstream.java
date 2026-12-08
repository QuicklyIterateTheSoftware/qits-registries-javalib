package eu.wohlben.qits.npm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.blobstore.control.BlobStore;
import eu.wohlben.qits.artifacts.control.NpmPackageName;
import eu.wohlben.qits.artifacts.control.NpmRegistryService;
import eu.wohlben.qits.artifacts.error.NpmException;
import eu.wohlben.qits.http.RawHttpClient;
import io.quarkus.runtime.configuration.MemorySize;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The {@code NPM_PROXY} miss path: everything this service does that leaves the deployment.
 *
 * <p>Two documents with opposite cache semantics, which is the whole design:
 *
 * <ul>
 *   <li>A <b>packument mutates</b> — a new version appears upstream with nothing here changing — so
 *       it is cached with a TTL and revalidated with {@code ETag}/{@code If-None-Match}. When
 *       upstream cannot be reached the stale copy is served anyway: CI keeps installing through an
 *       npmjs outage, which is half of why the proxy exists.
 *   <li>A <b>tarball is immutable</b>, so a hit never leaves the process and a miss is fetched once
 *       and cached forever. It streams through {@link BlobStore#stage} — hashing while streaming,
 *       for free — so a large package never materialises in heap.
 * </ul>
 *
 * <p>A packument is the one thing here that does sit in heap, as the String the cache column holds,
 * and npmjs' largest run to tens of megabytes. Every proxied read of one therefore happens under a
 * {@link PackumentLease}: a permit from a small fair semaphore, taken before the document is loaded
 * and given back when its reader is done with it, so concurrent installs queue rather than multiply
 * that cost past the heap.
 *
 * <p><b>Nothing here verifies upstream's hashes, deliberately.</b> The packument we re-emit carries
 * upstream's {@code integrity} unmodified, and the client verifies the bytes against it end to end —
 * so the proxy cannot silently corrupt a package even in principle, and a mid-flight check here
 * would only add a way for a stale-but-correct upstream document to break an install this service
 * had no business breaking.
 *
 * <p>This is the <b>first outbound TLS</b> in the process, and the plainest possible client is the
 * point: a JDK {@link HttpClient} needs no extension, no reflection registration and no new
 * dependency, so the native binary gets exactly one new thing to be right about. Real-npmjs TLS is
 * unreachable from this repo's test suite by construction (clone-alone, no network — the proxy
 * suite drives an in-process stub), so it takes one manual smoke on a deployment; see the README.
 */
@ApplicationScoped
@RawHttpClient(reason = "registry.npmjs.org (or the configured upstream) is not a qits service: "
    + "no platform headers or trace ids belong on a request to the public npm registry")
public class NpmUpstream {

  private static final Logger LOG = Logger.getLogger(NpmUpstream.class);

  /**
   * An <b>instance</b> field, not a static one, for the reason spelled out on {@code
   * PostReceiveNotifier}'s: a static {@code HttpClient} is built by the class initialiser, which
   * under GraalVM runs at image-build time, and native-image then refuses the image over an
   * {@code HttpClientFacade} in the heap. {@code @ApplicationScoped} still means one client per
   * process — just one created when the process starts rather than when it was compiled.
   */
  private final HttpClient http =
      HttpClient.newBuilder()
          .connectTimeout(Duration.ofSeconds(10))
          .followRedirects(HttpClient.Redirect.NORMAL)
          .build();

  @Inject NpmRegistryService registry;
  @Inject BlobStore blobStore;
  @Inject ObjectMapper json;

  @ConfigProperty(name = "qits.artifacts.npm.proxy.upstream", defaultValue = "https://registry.npmjs.org")
  String upstream;

  @ConfigProperty(name = "qits.artifacts.npm.proxy.packument-ttl", defaultValue = "PT5M")
  Duration packumentTtl;

  @ConfigProperty(name = "qits.artifacts.npm.max-publish-size", defaultValue = "32M")
  MemorySize maxTarballSize;

  /**
   * How many proxied packuments may be in memory at once, process-wide. Each one is held as a
   * String for as long as it is being served or searched, and the largest npmjs documents run to
   * tens of megabytes — so without a bound, a handful of concurrent installs touching vite and
   * typescript is enough to exhaust a native image's heap. Callers over the bound wait their turn;
   * nothing is refused.
   */
  @ConfigProperty(name = "qits.artifacts.npm.proxy.packument-concurrency", defaultValue = "4")
  int packumentConcurrency;

  /** Fair, so a waiter is served in arrival order rather than starved by later arrivals. */
  private Semaphore packumentPermits;

  /**
   * Whether this thread already holds a permit. Every caller takes exactly one at its own edge, but
   * a nested take on one thread would wait on itself forever once the bound is reached, so a lease
   * opened inside another one rides on it instead.
   */
  private final ThreadLocal<Boolean> holdingPermit = new ThreadLocal<>();

  private final AtomicInteger permitsHeld = new AtomicInteger();
  private final AtomicInteger peakPermitsHeld = new AtomicInteger();

  @PostConstruct
  void createPermits() {
    packumentPermits = new Semaphore(Math.max(1, packumentConcurrency), true);
  }

  /**
   * One proxied packument document, held under a permit until {@link #close()}. Its holder must
   * close it once the document is no longer needed — for a GET, once the response is written.
   */
  public final class PackumentLease implements AutoCloseable {

    private final boolean owned;
    private boolean closed;
    private String document;

    private PackumentLease(boolean owned) {
      this.owned = owned;
    }

    /** Upstream's document verbatim: the {@code dist.tarball} rewrite is the server's job. */
    public String document() {
      return document;
    }

    @Override
    public void close() {
      document = null;
      if (owned && !closed) {
        closed = true;
        holdingPermit.remove();
        permitsHeld.decrementAndGet();
        packumentPermits.release();
      }
    }
  }

  /**
   * The upstream packument for this package, from cache when fresh and from upstream otherwise,
   * under a packument permit taken <b>before</b> the document is loaded.
   *
   * <p>Returned <b>as upstream wrote it</b>: the {@code dist.tarball} rewrite happens in {@link
   * NpmPackuments#rewrite} at serve time, because its target depends on the request, and because
   * the original URLs are what {@link #fetchTarball} needs on a miss.
   */
  public PackumentLease openPackument(String repository, NpmPackageName pkg) {
    PackumentLease lease = new PackumentLease(acquirePermit());
    try {
      lease.document = loadPackument(repository, pkg);
      return lease;
    } catch (RuntimeException failed) {
      lease.close();
      throw failed;
    }
  }

  /** The package's dist-tags, read out of upstream's document without parsing the rest of it. */
  public Map<String, String> distTags(String repository, NpmPackageName pkg) {
    try (PackumentLease lease = openPackument(repository, pkg)) {
      return NpmPackuments.distTags(json, lease.document());
    }
  }

  /** How many permits are held right now. */
  int permitsHeld() {
    return permitsHeld.get();
  }

  /** The most permits ever held at once since the last reset — what the concurrency suite reads. */
  int peakPermitsHeld() {
    return peakPermitsHeld.get();
  }

  void resetPeakPermitsHeld() {
    peakPermitsHeld.set(permitsHeld.get());
  }

  private boolean acquirePermit() {
    if (Boolean.TRUE.equals(holdingPermit.get())) {
      return false;
    }
    try {
      packumentPermits.acquire();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new NpmException(503, "interrupted waiting to read a packument");
    }
    holdingPermit.set(Boolean.TRUE);
    peakPermitsHeld.accumulateAndGet(permitsHeld.incrementAndGet(), Math::max);
    return true;
  }

  /** The caller holds a permit. */
  private String loadPackument(String repository, NpmPackageName pkg) {
    Optional<NpmRegistryService.CachedPackument> cached =
        registry.findProxyPackument(repository, pkg.full());

    if (cached.isPresent()
        && cached.get().fetchedAt().isAfter(Instant.now().minus(packumentTtl))) {
      return cached.get().doc();
    }

    HttpRequest.Builder request = HttpRequest.newBuilder(packumentUri(pkg))
        .timeout(Duration.ofSeconds(30))
        .header("Accept", "application/json")
        .GET();
    cached
        .map(NpmRegistryService.CachedPackument::etag)
        .filter(etag -> etag != null && !etag.isBlank())
        .ifPresent(etag -> request.header("If-None-Match", etag));

    HttpResponse<String> response;
    try {
      response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return serveStaleOrFail(cached, pkg, interrupted);
    } catch (Exception unreachable) {
      return serveStaleOrFail(cached, pkg, unreachable);
    }

    if (response.statusCode() == 304 && cached.isPresent()) {
      registry.touchProxyPackument(repository, pkg.full(), etagOf(response), Instant.now());
      return cached.get().doc();
    }
    if (response.statusCode() == 200) {
      String doc = response.body();
      // Validated before it is stored: a body that is not JSON must not become a cache entry that
      // then serves for the whole TTL. Scanned, not parsed into a tree — see NpmPackuments.
      NpmPackuments.requireJson(json, doc);
      registry.storeProxyPackument(repository, pkg.full(), doc, etagOf(response), Instant.now());
      return doc;
    }
    if (response.statusCode() == 404 && cached.isEmpty()) {
      throw new NpmException(404, "no such package upstream: " + pkg.full());
    }
    // Anything else — a 5xx, a rate limit, an unexpected redirect loop — is upstream having a bad
    // day, which is exactly the case the stale copy exists for.
    return serveStaleOrFail(
        cached, pkg, new NpmException(502, "upstream answered " + response.statusCode()));
  }

  /**
   * Pulls one version's tarball through, records it, and returns the row the tarball route serves
   * from — so that route stays <b>one</b> code path for both repository types.
   */
  public NpmRegistryService.StoredVersion fetchTarball(
      String repository, NpmPackageName pkg, String version) {

    // The permit covers the packument read only, not the tarball download below: that streams
    // into the blob store, and holding a permit through it would queue packuments behind tarballs.
    JsonNode manifest;
    try (PackumentLease lease = openPackument(repository, pkg)) {
      manifest = NpmPackuments.versionManifest(json, lease.document(), version);
    }
    if (manifest == null) {
      throw new NpmException(404, "upstream has no " + pkg.full() + "@" + version);
    }
    JsonNode dist = manifest.path("dist");
    String tarball = dist.path("tarball").asText(null);
    URI source =
        tarball == null || tarball.isBlank()
            // A packument with no dist.tarball is not something npmjs produces, but a private
            // upstream might: falling back to the canonical layout beats a 500.
            ? URI.create(base() + "/" + pkg.full() + "/-/" + pkg.tarballFile(version))
            : URI.create(tarball);

    BlobStore.StagedBlob staged;
    try {
      HttpResponse<InputStream> response =
          http.send(
              HttpRequest.newBuilder(source).timeout(Duration.ofMinutes(10)).GET().build(),
              HttpResponse.BodyHandlers.ofInputStream());
      if (response.statusCode() != 200) {
        throw new NpmException(
            502,
            "upstream answered " + response.statusCode() + " for the tarball of " + pkg.full()
                + "@" + version);
      }
      try (InputStream body = response.body()) {
        staged = blobStore.stage(body, maxTarballSize.asLongValue());
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new NpmException(502, "interrupted fetching " + pkg.full() + "@" + version);
    } catch (NpmException already) {
      throw already;
    } catch (eu.wohlben.qits.blobstore.error.PayloadTooLargeException tooLarge) {
      // NOT "unreachable": upstream answered and streamed until the size cap tripped. The maven
      // proxy misreported exactly this on 2026-09-01 and the message sent everyone to the network.
      throw new NpmException(
          413,
          pkg.full()
              + "@"
              + version
              + " is larger than qits.artifacts.npm.max-publish-size ("
              + maxTarballSize.asLongValue()
              + " bytes) and was not cached — raise the cap to proxy it");
    } catch (Exception unreachable) {
      LOG.debugf(unreachable, "npm proxy: could not fetch %s@%s", pkg.full(), version);
      throw new NpmException(
          502,
          "upstream npm registry is unreachable and "
              + pkg.full()
              + "@"
              + version
              + " is not cached");
    }
    blobStore.promote(staged);

    registry.recordProxiedVersion(
        repository,
        pkg.full(),
        version,
        staged.sha256(),
        dist.path("integrity").asText(null),
        dist.path("shasum").asText(null),
        manifest.toString());

    return registry
        .findVersion(repository, pkg.full(), version)
        .orElseThrow(() -> new NpmException(500, "the version just written is not readable back"));
  }

  private String serveStaleOrFail(
      Optional<NpmRegistryService.CachedPackument> cached, NpmPackageName pkg, Throwable why) {
    if (cached.isPresent()) {
      LOG.debugf(why, "npm proxy: serving %s stale — upstream unavailable", pkg.full());
      return cached.get().doc();
    }
    throw new NpmException(
        502, "upstream npm registry is unreachable and " + pkg.full() + " is not cached");
  }

  /** npm sends a scoped name percent-encoded, and so does this — upstream accepts both. */
  private URI packumentUri(NpmPackageName pkg) {
    return URI.create(base() + "/" + pkg.full().replace("/", "%2f"));
  }

  private String base() {
    return upstream.endsWith("/") ? upstream.substring(0, upstream.length() - 1) : upstream;
  }

  private static String etagOf(HttpResponse<?> response) {
    return response.headers().firstValue("etag").orElse(null);
  }
}
