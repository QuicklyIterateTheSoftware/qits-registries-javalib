package eu.wohlben.qits.blobstore.control;

import eu.wohlben.qits.blobstore.entity.RepositoryTypeProfile;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.Set;

/**
 * Regenerated test baselines (screenshot PNGs, HTML freezes, a JSON manifest, woff2 fonts) that
 * used to be committed to git. Keyed by the source repository and the file's path in it.
 *
 * <p>Baselines are never garbage-collected: the library has no per-type retention, so keeping them
 * is the consuming service's sweep not selecting this type (as for {@code ci-screenshots}).
 */
@ApplicationScoped
public class CiBaselinesProfile implements RepositoryTypeProfile {

  public static final String KEY = "CI_BASELINES";

  @Override
  public String key() {
    return KEY;
  }

  @Override
  public boolean allowsValidatedUploads() {
    return true;
  }

  @Override
  public Set<String> allowedMediaTypes() {
    return Set.of("image/png", "text/html", "application/json", "font/woff2");
  }

  @Override
  public Set<String> requiredMetadataKeys() {
    return Set.of(MetadataKeys.GIT_REPOSITORY_NAME, MetadataKeys.PATH);
  }

  @Override
  public long maxBytes() {
    return 64L * 1024 * 1024;
  }
}
