package eu.wohlben.qits.blobstore.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import eu.wohlben.qits.blobstore.error.BadRequestException;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class CiBaselinesUploadTest extends ArtifactsTestSupport {

  @Inject BlobService blobService;

  @Inject ArtifactRepositoryService repositoryService;

  @BeforeEach
  void seed() {
    repositoryService.ensure("ci-baselines", CiBaselinesProfile.KEY);
  }

  private static Map<String, String> meta(String path) {
    Map<String, String> m = new HashMap<>();
    m.put("git.repository.name", "qits-landing-app");
    m.put("qits.path", path);
    return m;
  }

  private void up(String type, byte[] body, String path) {
    var r = blobService.upload("ci-baselines", type, meta(path), new ByteArrayInputStream(body));
    assertEquals(64, r.id().length());
  }

  @Test
  void eachAllowedMediaTypeIsAccepted() {
    up("image/png", TestMedia.png(10, 10, 1), "a/shot.png");
    up(
        "text/html",
        "<html><body><svg width=\"1\"></svg></body></html>".getBytes(StandardCharsets.UTF_8),
        "a/freeze.html");
    up("application/json", "{\"a\":1}".getBytes(StandardCharsets.UTF_8), "a/manifest.json");
    byte[] woff = "wOF2....font-bytes".getBytes(StandardCharsets.ISO_8859_1);
    up("font/woff2", woff, "a/font.woff2");
  }

  @Test
  void aMissingRequiredKeyIsRefused() {
    Map<String, String> m = meta("a/shot.png");
    m.remove("qits.path");
    assertThrows(
        BadRequestException.class,
        () ->
            blobService.upload(
                "ci-baselines",
                "image/png",
                m,
                new ByteArrayInputStream(TestMedia.png(10, 10, 2))));
  }

  @Test
  void aJsonBodyOfEighteenMegabytesIsAccepted() {
    byte[] body = new byte[18 * 1024 * 1024];
    Arrays.fill(body, (byte) ' ');
    body[0] = '{';
    body[body.length - 1] = '}';
    up("application/json", body, "a/big.json");
  }

  @Test
  void aVideoIsStillRefused() {
    assertThrows(
        BadRequestException.class,
        () ->
            blobService.upload(
                "ci-baselines",
                "video/mp4",
                meta("x.mp4"),
                new ByteArrayInputStream(TestMedia.mp4(1))));
  }
}
