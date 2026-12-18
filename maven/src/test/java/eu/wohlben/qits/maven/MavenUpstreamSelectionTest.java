package eu.wohlben.qits.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.smallrye.config.SmallRyeConfigBuilder;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Which upstream a MAVEN_PROXY repository's misses go to: its own entry, else the default. */
class MavenUpstreamSelectionTest {

  private static final String DEFAULT = "https://repo1.maven.org/maven2";

  private static MavenUpstream upstream(Map<String, String> properties) {
    MavenUpstream upstream = new MavenUpstream();
    upstream.upstream = DEFAULT;
    upstream.config = new SmallRyeConfigBuilder().withSources(
        new io.smallrye.config.PropertiesConfigSource(properties, "test", 100)).build();
    return upstream;
  }

  @Test
  void repositoryWithItsOwnEntryUsesIt() {
    MavenUpstream upstream =
        upstream(Map.of("qits.artifacts.maven.proxy.upstreams.\"google\"", "https://maven.google.com"));
    assertEquals("https://maven.google.com", upstream.upstreamFor("google"));
  }

  @Test
  void repositoryWithoutAnEntryUsesTheDefault() {
    MavenUpstream upstream =
        upstream(Map.of("qits.artifacts.maven.proxy.upstreams.\"google\"", "https://maven.google.com"));
    assertEquals(DEFAULT, upstream.upstreamFor("central"));
    assertEquals(DEFAULT, upstream(Map.of()).upstreamFor("google"));
  }

  @Test
  void repositoriesResolveIndependently() {
    MavenUpstream upstream =
        upstream(
            Map.of(
                "qits.artifacts.maven.proxy.upstreams.\"google\"", "https://maven.google.com",
                "qits.artifacts.maven.proxy.upstreams.\"other\"", "https://example.test/m2"));
    assertEquals("https://maven.google.com", upstream.upstreamFor("google"));
    assertEquals("https://example.test/m2", upstream.upstreamFor("other"));
    assertEquals(DEFAULT, upstream.upstreamFor("central"));
  }
}
