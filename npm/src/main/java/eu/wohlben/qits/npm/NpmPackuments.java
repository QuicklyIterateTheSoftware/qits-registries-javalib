package eu.wohlben.qits.npm;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.wohlben.qits.artifacts.control.NpmPackageName;
import eu.wohlben.qits.artifacts.control.NpmRegistryService;
import eu.wohlben.qits.blobstore.error.InternalServerErrorException;
import eu.wohlben.qits.artifacts.error.NpmException;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Packument assembly, for both repository types.
 *
 * <p>A packument is npm's index of a package: {@code dist-tags}, and every version's manifest under
 * {@code versions}. For the hosted type it is <b>derived state</b>, built here per request from
 * {@code npm_version} + {@code npm_dist_tag} rows and never stored — the same reasoning that keeps
 * OCI tags in one table, so a packument cannot become a second source of truth that drifts from the
 * rows. For the proxy it is upstream's document with one field per version rewritten, streamed.
 *
 * <p>{@code dist.tarball} is the reason both paths run through here rather than one being a stored
 * blob. npm refuses a relative tarball URL, and the absolute one it needs depends on <b>the
 * request</b> — the gateway's {@code X-Forwarded-Host} from outside, the authority actually dialled
 * on qits-net from inside — so it cannot be computed once and kept. It is not a config key either:
 * naming a deployment fact in configuration is how the wrong host ends up in a document nobody
 * notices until an install fails.
 *
 * <p>The hosted side is {@link JsonNode} in and {@link ObjectNode} out; the proxy side is {@link
 * JsonParser} in and {@link JsonGenerator} out, because an upstream packument is too large to hold
 * as a tree per request. No DTO is bound, ever: a type serialised only inside a raw Vert.x handler
 * is invisible to the native-image build, which is the {@code dto/UploadResult} scar this whole
 * stack is written to avoid re-earning.
 */
final class NpmPackuments {

  static final String NOT_JSON = "upstream returned a packument that is not JSON";

  private NpmPackuments() {}

  /**
   * The absolute URL a client will fetch a tarball from — npmjs' own layout, {@code
   * <base>/<name>/-/<unscoped>-<version>.tgz}, with the scope spelled out rather than encoded.
   *
   * <p>The <b>unscoped</b> file name is what makes the tarball route able to recover the version
   * from the path, since the package name is already known from the segments before it. Emitting a
   * different shape here would still install, but would break that recovery — so this function and
   * {@link NpmPackageName#versionOfTarball} are two halves of one decision.
   */
  static String tarballUrl(String base, NpmPackageName pkg, String version) {
    return base + "/" + pkg.full() + "/-/" + pkg.tarballFile(version);
  }

  /** The hosted packument: assembled from rows, with {@code dist} rebuilt from stored hashes. */
  static ObjectNode hosted(
      ObjectMapper json,
      NpmPackageName pkg,
      List<NpmRegistryService.StoredVersion> versions,
      Map<String, String> distTags,
      String tarballBase) {

    ObjectNode root = json.createObjectNode();
    root.put("_id", pkg.full());
    root.put("name", pkg.full());

    ObjectNode tags = root.putObject("dist-tags");
    distTags.forEach(tags::put);

    ObjectNode versionsNode = root.putObject("versions");
    for (NpmRegistryService.StoredVersion stored : versions) {
      ObjectNode manifest = parseObject(json, stored.manifestJson(), pkg.full());
      // The manifest is stored exactly as published, so it may carry the publishing client's own
      // guess at dist.tarball. Overriding the three fields we own — rather than replacing `dist`
      // wholesale — keeps fileCount/unpackedSize and anything else npm has added since.
      ObjectNode dist =
          manifest.path("dist").isObject()
              ? (ObjectNode) manifest.get("dist")
              : manifest.putObject("dist");
      dist.put("tarball", tarballUrl(tarballBase, pkg, stored.version()));
      dist.put("shasum", stored.shasum());
      dist.put("integrity", stored.integrity());
      manifest.put("name", pkg.full());
      manifest.put("version", stored.version());
      versionsNode.set(stored.version(), manifest);
    }
    return root;
  }

  /**
   * Opens a stored upstream packument for streaming, positioned on its first token — which is
   * checked here, before any response head exists to make the answer a status rather than a reset.
   */
  static JsonParser openObject(ObjectMapper json, String document) {
    JsonParser parser;
    try {
      parser = json.getFactory().createParser(document);
      if (parser.nextToken() == JsonToken.START_OBJECT) {
        return parser;
      }
    } catch (IOException unreadable) {
      throw new NpmException(502, NOT_JSON);
    }
    closeQuietly(parser);
    throw new NpmException(502, "upstream returned a packument that is not a JSON object");
  }

  /**
   * Upstream's packument, copied token by token from {@code parser} to {@code out}, with every
   * {@code versions.<v>.dist.tarball} pointed back at this proxy.
   *
   * <p>Only that one field per version moves. Everything else — and {@code integrity} in
   * particular — is re-emitted <b>unmodified</b>, in upstream's order and with upstream's number
   * text, which is what makes the proxy incapable of silently corrupting a package even in
   * principle: the client verifies the bytes it downloads against a hash this service never
   * computed and cannot forge without upstream's cooperation.
   *
   * <p>Streamed rather than read as a tree because a packument is tens of megabytes (vite's is
   * 39 MB) and a tree costs several times that per request; this costs the parser's and the
   * generator's buffers. A version without a {@code dist} object gets one, and a {@code dist} that
   * is not an object is replaced by one, both holding just the {@code tarball} — so every version
   * still names a URL a client can fetch here. Only the top-level {@code versions} is touched: a
   * {@code dist} or {@code tarball} key anywhere else is somebody's data.
   *
   * @param parser as {@link #openObject} returns it, on the root's {@code START_OBJECT}
   */
  static void rewrite(JsonParser parser, JsonGenerator out, NpmPackageName pkg, String tarballBase)
      throws IOException {
    out.writeStartObject();
    while (parser.nextToken() == JsonToken.FIELD_NAME) {
      String field = parser.currentName();
      out.writeFieldName(field);
      if (parser.nextToken() == JsonToken.START_OBJECT && "versions".equals(field)) {
        rewriteVersions(parser, out, pkg, tarballBase);
      } else {
        copyValue(parser, out);
      }
    }
    out.writeEndObject();
  }

  /**
   * The {@code {tag: version}} map out of a stored packument, without reading the rest of it into
   * memory. A document whose {@code dist-tags} is absent or not an object has no tags — what {@code
   * path("dist-tags")} on a tree answered.
   */
  static Map<String, String> distTags(ObjectMapper json, String document) {
    Map<String, String> tags = new LinkedHashMap<>();
    JsonNode declared = topLevelSubtree(json, document, "dist-tags", null);
    if (declared != null && declared.isObject()) {
      for (Map.Entry<String, JsonNode> entry : declared.properties()) {
        tags.put(entry.getKey(), entry.getValue().asText());
      }
    }
    return tags;
  }

  /**
   * One version's manifest out of a stored packument — the only subtree read as a tree, since it is
   * what gets recorded — or null when the document has no such version object.
   */
  static JsonNode versionManifest(ObjectMapper json, String document, String version) {
    JsonNode manifest = topLevelSubtree(json, document, "versions", version);
    return manifest != null && manifest.isObject() ? manifest : null;
  }

  /**
   * {@code document[field]}, or {@code document[field][key]} when {@code key} is given, read as a
   * tree while everything around it is only scanned. Null when absent; a document that is not JSON
   * is upstream's 502, as it was when the whole thing was parsed.
   */
  private static JsonNode topLevelSubtree(
      ObjectMapper json, String document, String field, String key) {
    try (JsonParser parser = json.getFactory().createParser(document)) {
      if (parser.nextToken() != JsonToken.START_OBJECT) {
        return null;
      }
      while (parser.nextToken() == JsonToken.FIELD_NAME) {
        String name = parser.currentName();
        JsonToken value = parser.nextToken();
        if (!field.equals(name)) {
          parser.skipChildren();
          continue;
        }
        if (key == null) {
          return json.readTree(parser);
        }
        if (value != JsonToken.START_OBJECT) {
          return null;
        }
        while (parser.nextToken() == JsonToken.FIELD_NAME) {
          String candidate = parser.currentName();
          parser.nextToken();
          if (key.equals(candidate)) {
            return json.readTree(parser);
          }
          parser.skipChildren();
        }
        return null;
      }
      return null;
    } catch (IOException unreadable) {
      throw new NpmException(502, NOT_JSON);
    }
  }

  /**
   * Walks every token of {@code document} without keeping any of them: whether upstream's body is
   * JSON at all, decided before it is allowed to become a cache entry that serves for the TTL.
   */
  static void requireJson(ObjectMapper json, String document) {
    try (JsonParser parser = json.getFactory().createParser(document)) {
      if (parser.nextToken() == null) {
        throw new NpmException(502, NOT_JSON);
      }
      parser.skipChildren();
      // One value and nothing after it: trailing bytes are a truncated or concatenated body.
      if (parser.nextToken() != null) {
        throw new NpmException(502, NOT_JSON);
      }
    } catch (IOException unreadable) {
      throw new NpmException(502, NOT_JSON);
    }
  }

  private static void rewriteVersions(
      JsonParser parser, JsonGenerator out, NpmPackageName pkg, String tarballBase)
      throws IOException {
    out.writeStartObject();
    while (parser.nextToken() == JsonToken.FIELD_NAME) {
      String version = parser.currentName();
      out.writeFieldName(version);
      if (parser.nextToken() == JsonToken.START_OBJECT) {
        rewriteManifest(parser, out, tarballUrl(tarballBase, pkg, version));
      } else {
        // Not a manifest; nothing in it names a tarball, so it goes through as it came.
        copyValue(parser, out);
      }
    }
    out.writeEndObject();
  }

  private static void rewriteManifest(JsonParser parser, JsonGenerator out, String tarball)
      throws IOException {
    out.writeStartObject();
    boolean dist = false;
    while (parser.nextToken() == JsonToken.FIELD_NAME) {
      String field = parser.currentName();
      out.writeFieldName(field);
      JsonToken value = parser.nextToken();
      if (!"dist".equals(field)) {
        copyValue(parser, out);
        continue;
      }
      dist = true;
      if (value == JsonToken.START_OBJECT) {
        rewriteDist(parser, out, tarball);
      } else {
        // Replaced in place, as putObject did on the tree.
        parser.skipChildren();
        writeDist(out, tarball);
      }
    }
    if (!dist) {
      out.writeFieldName("dist");
      writeDist(out, tarball);
    }
    out.writeEndObject();
  }

  private static void rewriteDist(JsonParser parser, JsonGenerator out, String tarball)
      throws IOException {
    out.writeStartObject();
    boolean written = false;
    while (parser.nextToken() == JsonToken.FIELD_NAME) {
      String field = parser.currentName();
      out.writeFieldName(field);
      parser.nextToken();
      if ("tarball".equals(field)) {
        parser.skipChildren();
        out.writeString(tarball);
        written = true;
      } else {
        copyValue(parser, out);
      }
    }
    if (!written) {
      out.writeStringField("tarball", tarball);
    }
    out.writeEndObject();
  }

  private static void writeDist(JsonGenerator out, String tarball) throws IOException {
    out.writeStartObject();
    out.writeStringField("tarball", tarball);
    out.writeEndObject();
  }

  /** Copies the value the parser is on — a scalar, or a whole structure — unchanged. */
  private static void copyValue(JsonParser parser, JsonGenerator out) throws IOException {
    int depth = 0;
    JsonToken token = parser.currentToken();
    while (true) {
      switch (token) {
        // The number's own text, not a double or BigDecimal round trip: 1.10 stays 1.10 and a
        // 30-digit integer stays 30 digits.
        case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> out.writeNumber(parser.getText());
        default -> out.copyCurrentEvent(parser);
      }
      if (token.isStructStart()) {
        depth++;
      } else if (token.isStructEnd()) {
        depth--;
      }
      if (depth == 0) {
        return;
      }
      token = parser.nextToken();
      if (token == null) {
        throw new IOException("the packument ends inside a value");
      }
    }
  }

  static void closeQuietly(JsonParser parser) {
    try {
      parser.close();
    } catch (IOException ignored) {
      // a parser over a String holds nothing worth reporting
    }
  }

  private static ObjectNode parseObject(ObjectMapper json, String text, String what) {
    try {
      JsonNode node = json.readTree(text);
      if (node != null && node.isObject()) {
        return (ObjectNode) node;
      }
    } catch (Exception unreadable) {
      // fall through to the same error: a stored manifest that will not parse is a 500 either way
    }
    throw new InternalServerErrorException(
        "stored manifest for " + what + " is not a JSON object");
  }
}
