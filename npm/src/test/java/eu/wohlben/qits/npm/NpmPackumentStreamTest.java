package eu.wohlben.qits.npm;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.wohlben.qits.artifacts.control.NpmPackageName;
import eu.wohlben.qits.artifacts.error.NpmException;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The proxy's packument rewrite, token by token, without Quarkus or HTTP.
 *
 * <p>What it must prove is what the tree version got for free: one field per version moves and
 * nothing else does — not a value, not an order, not a digit of a number. The client verifies a
 * tarball against the {@code integrity} this copies through, so a rewrite that changed anything
 * but {@code dist.tarball} would be a corruption, not a formatting difference.
 */
class NpmPackumentStreamTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String BASE = "https://proxy.example/artifacts/npm/npmjs";
  private static final NpmPackageName PKG = NpmPackageName.parse("@scope/thing");

  @Test
  void everyVersionsTarballPointsHereAndNothingElseMoves() {
    // Compact, ASCII and in the generator's own spelling, so the only difference a faithful copy
    // can produce is the two URLs: comparing text proves order and values at once.
    String input =
        "{\"_id\":\"@scope/thing\",\"name\":\"@scope/thing\",\"dist-tags\":{\"latest\":\"1.1.0\"},"
            + "\"versions\":{"
            + "\"1.0.0\":{\"name\":\"@scope/thing\",\"version\":\"1.0.0\",\"dist\":{"
            + "\"integrity\":\"sha512-abc==\",\"shasum\":\"deadbeef\","
            + "\"tarball\":\"https://registry.npmjs.org/@scope/thing/-/thing-1.0.0.tgz\","
            + "\"fileCount\":3,\"signatures\":[{\"keyid\":\"k\",\"sig\":\"s\"}]}},"
            + "\"1.1.0\":{\"dist\":{\"tarball\":\"https://registry.npmjs.org/@scope/thing/-/thing-1.1.0.tgz\","
            + "\"integrity\":\"sha512-def==\"},\"version\":\"1.1.0\"}},"
            + "\"time\":{\"1.0.0\":\"2020-01-01T00:00:00.000Z\"},\"_upstream\":true}";

    String expected =
        input
            .replace(
                "https://registry.npmjs.org/@scope/thing/-/thing-1.0.0.tgz",
                BASE + "/@scope/thing/-/thing-1.0.0.tgz")
            .replace(
                "https://registry.npmjs.org/@scope/thing/-/thing-1.1.0.tgz",
                BASE + "/@scope/thing/-/thing-1.1.0.tgz");
    assertEquals(expected, rewrite(input));
  }

  @Test
  void aVersionWithoutDistGetsOneAndANonObjectDistIsReplacedInPlace() {
    String input =
        "{\"versions\":{"
            + "\"1.0.0\":{\"version\":\"1.0.0\"},"
            + "\"2.0.0\":{\"dist\":\"nonsense\",\"version\":\"2.0.0\"},"
            + "\"3.0.0\":{\"dist\":{\"shasum\":\"x\"}}}}";

    assertEquals(
        "{\"versions\":{"
            + "\"1.0.0\":{\"version\":\"1.0.0\",\"dist\":{\"tarball\":\"" + url("1.0.0") + "\"}},"
            + "\"2.0.0\":{\"dist\":{\"tarball\":\"" + url("2.0.0") + "\"},\"version\":\"2.0.0\"},"
            + "\"3.0.0\":{\"dist\":{\"shasum\":\"x\",\"tarball\":\"" + url("3.0.0") + "\"}}}}",
        rewrite(input));
  }

  @Test
  void keysNamedVersionsDistOrTarballAnywhereElseAreSomebodysData() {
    String input =
        "{\"tarball\":\"top\",\"dist\":{\"tarball\":\"top-dist\"},"
            + "\"time\":{\"versions\":{\"1.0.0\":{\"dist\":{\"tarball\":\"time\"}}}},"
            + "\"versions\":{\"1.0.0\":{"
            + "\"dependencies\":{\"dist\":\"^1.0.0\",\"tarball\":\"^2.0.0\"},"
            + "\"versions\":{\"9.9.9\":{\"dist\":{\"tarball\":\"nested\"}}},"
            + "\"dist\":{\"tarball\":\"old\",\"signatures\":[{\"tarball\":\"deeper\"}],"
            + "\"x\":{\"tarball\":\"deeper-still\"}}}}}";

    assertEquals(input.replace("\"old\"", "\"" + url("1.0.0") + "\""), rewrite(input));
  }

  @Test
  void aVersionEntryThatIsNotAnObjectIsCopiedUntouched() {
    String input =
        "{\"versions\":{\"0.0.1\":\"deprecated\",\"0.0.2\":null,\"0.0.3\":[1,{\"dist\":2}],"
            + "\"0.0.4\":7}}";
    assertEquals(input, rewrite(input));
  }

  @Test
  void aVersionsThatIsNotAnObjectIsCopiedUntouched() {
    String input = "{\"versions\":[{\"dist\":{\"tarball\":\"x\"}}],\"name\":\"n\"}";
    assertEquals(input, rewrite(input));
  }

  @Test
  void numbersKeepTheirTextExactly() {
    String input =
        "{\"big\":123456789012345678901234567890123,\"neg\":-98765432109876543210,"
            + "\"dec\":1.10,\"exp\":1E+400,\"tiny\":4.9e-400,\"negzero\":-0.0,\"long\":"
            + "3.14159265358979323846264338327950288419716939937510,"
            + "\"versions\":{\"1.0.0\":{\"unpackedSize\":12345678901234567890,"
            + "\"dist\":{\"tarball\":\"t\",\"fileCount\":1.000}}}}";
    assertEquals(input.replace("\"t\"", "\"" + url("1.0.0") + "\""), rewrite(input));
  }

  @Test
  void nonAsciiAndEscapesSurviveAsTheSameValues() throws Exception {
    String input =
        "{\"description\":\"h\\u00e9llo — 日本語 😀 \\\"quoted\\\" back\\\\slash \\n\\t\\u2028"
            + " \\/ \\u0000 ctl\",\"maintainers\":[{\"name\":\"Zoë\"}],"
            + "\"versions\":{\"1.0.0-ü\":{\"dist\":{\"tarball\":\"t\",\"integrity\":\"sha512-+/=\"}}}}";

    JsonNode out = JSON.readTree(rewrite(input));
    ObjectNode expected = (ObjectNode) JSON.readTree(input);
    ((ObjectNode) expected.path("versions").path("1.0.0-ü").path("dist"))
        .put("tarball", url("1.0.0-ü"));
    assertEquals(expected, out);
  }

  @Test
  void aLargeRealisticDocumentEqualsTheTreeRewriteInValueAndOrder() throws Exception {
    // Built by a generator, so arbitrary nesting, every scalar type and a few hundred versions — and
    // compared field by field in order against what the old tree rewrite produced.
    ObjectNode root = JSON.createObjectNode();
    root.put("_id", "@scope/thing").put("_rev", "12-abc");
    root.putObject("dist-tags").put("latest", "1.299.0").put("next", "2.0.0-rc.1");
    ObjectNode versions = root.putObject("versions");
    for (int i = 0; i < 300; i++) {
      ObjectNode manifest = versions.putObject("1." + i + ".0");
      manifest.put("name", "@scope/thing").put("version", "1." + i + ".0");
      manifest.putObject("dependencies").put("dist", "^" + i).put("versions", "~1");
      manifest.put("deprecated", i % 7 == 0 ? null : "no");
      manifest.put("ratio", i / 3.0);
      manifest.put("flag", i % 2 == 0);
      if (i % 5 != 0) {
        manifest
            .putObject("dist")
            .put("integrity", "sha512-" + i)
            .put("tarball", "https://registry.npmjs.org/x-" + i + ".tgz")
            .put("unpackedSize", 1000L * i);
      }
      manifest.putArray("keywords").add("a").add(i).addNull();
    }
    root.putObject("time").put("modified", "2024-01-01");
    String input = JSON.writeValueAsString(root);

    JsonNode out = JSON.readTree(rewrite(input));

    // Re-read rather than deep-copied, so both sides carry the node types a parse produces (a long
    // put() is a LongNode, the same digits parsed are an IntNode, and the two are not equal).
    ObjectNode expected = (ObjectNode) JSON.readTree(input);
    expected
        .path("versions")
        .properties()
        .forEach(
            entry -> {
              ObjectNode manifest = (ObjectNode) entry.getValue();
              ObjectNode dist =
                  manifest.path("dist").isObject()
                      ? (ObjectNode) manifest.get("dist")
                      : manifest.putObject("dist");
              dist.put("tarball", url(entry.getKey()));
            });
    assertEquals(expected, out);
    assertSameFieldOrder(expected, out);
  }

  @ParameterizedTest
  @ValueSource(strings = {"[]", "[{\"versions\":{}}]", "\"a string\"", "42", "null", "true"})
  void aTopLevelThatIsNotAnObjectIsA502BeforeAnythingIsWritten(String document) {
    NpmException refused =
        assertThrows(NpmException.class, () -> NpmPackuments.openObject(JSON, document));
    assertEquals(502, refused.statusCode());
    assertEquals("upstream returned a packument that is not a JSON object", refused.getMessage());
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "<html>bad gateway</html>", "{\"a\":1", "{\"a\":1}x", "{\"a\":}"})
  void aBodyThatIsNotJsonIsNeverCached(String body) {
    NpmException refused =
        assertThrows(NpmException.class, () -> NpmPackuments.requireJson(JSON, body));
    assertEquals(502, refused.statusCode());
    assertEquals(NpmPackuments.NOT_JSON, refused.getMessage());
  }

  @ParameterizedTest
  @ValueSource(strings = {"{}", "{\"versions\":{\"1.0.0\":{}}}", "[]", "\"s\"", " {\"a\":[1,2]} \n"})
  void anyJsonValueIsCacheable(String body) {
    // Whether it is an OBJECT is the serving side's 502, as it was before: caching is about JSON.
    assertDoesNotThrow(() -> NpmPackuments.requireJson(JSON, body));
  }

  @Test
  void distTagsAreReadWithoutTheRestAndOnlyFromTheTopLevel() {
    String document =
        "{\"versions\":{\"1.0.0\":{\"dist-tags\":{\"latest\":\"wrong\"}}},"
            + "\"dist-tags\":{\"latest\":\"1.0.0\",\"next\":\"2.0.0-rc.1\"},\"after\":[1,2]}";
    assertEquals(
        Map.of("latest", "1.0.0", "next", "2.0.0-rc.1"),
        NpmPackuments.distTags(JSON, document));
    assertEquals(Map.of(), NpmPackuments.distTags(JSON, "{\"dist-tags\":\"latest\"}"));
    assertEquals(Map.of(), NpmPackuments.distTags(JSON, "{\"name\":\"x\"}"));
    assertEquals(Map.of(), NpmPackuments.distTags(JSON, "[]"));
  }

  @Test
  void oneVersionsManifestIsReadAndAnythingElseIsAbsent() {
    String document =
        "{\"time\":{\"versions\":{\"1.0.0\":{\"wrong\":true}}},"
            + "\"versions\":{\"0.9.0\":{\"x\":1},\"1.0.0\":{\"version\":\"1.0.0\","
            + "\"dist\":{\"integrity\":\"sha512-i\"}},\"1.1.0\":\"not a manifest\"}}";
    JsonNode manifest = NpmPackuments.versionManifest(JSON, document, "1.0.0");
    assertEquals("sha512-i", manifest.path("dist").path("integrity").asText());
    assertEquals("{\"version\":\"1.0.0\",\"dist\":{\"integrity\":\"sha512-i\"}}", manifest.toString());
    assertNull(NpmPackuments.versionManifest(JSON, document, "1.1.0"));
    assertNull(NpmPackuments.versionManifest(JSON, document, "2.0.0"));
    assertNull(NpmPackuments.versionManifest(JSON, "{\"versions\":[]}", "1.0.0"));
  }

  @Test
  void aDocumentThatTurnsOutNotToBeJsonIsTheUpstream502() {
    NpmException refused =
        assertThrows(
            NpmException.class,
            () -> NpmPackuments.versionManifest(JSON, "{\"versions\":{\"1.0.0\":", "1.0.0"));
    assertEquals(502, refused.statusCode());
  }

  // --- plumbing ---------------------------------------------------------------------------------

  private static String url(String version) {
    return NpmPackuments.tarballUrl(BASE, PKG, version);
  }

  private static String rewrite(String input) {
    try (JsonParser parser = NpmPackuments.openObject(JSON, input)) {
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      try (JsonGenerator generator = JSON.getFactory().createGenerator(bytes)) {
        NpmPackuments.rewrite(parser, generator, PKG, BASE);
      }
      return bytes.toString(StandardCharsets.UTF_8);
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void assertSameFieldOrder(JsonNode expected, JsonNode actual) {
    if (expected.isObject()) {
      Iterator<String> want = expected.fieldNames();
      Iterator<String> got = actual.fieldNames();
      while (want.hasNext()) {
        String name = want.next();
        assertEquals(name, got.next(), "field order");
        assertSameFieldOrder(expected.get(name), actual.get(name));
      }
    } else if (expected.isArray()) {
      for (int i = 0; i < expected.size(); i++) {
        assertSameFieldOrder(expected.get(i), actual.get(i));
      }
    }
  }
}
