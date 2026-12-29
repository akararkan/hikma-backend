package ak.dev.nibras.app.moderation.safety;

import ak.dev.nibras.app.moderation.image.ImageModerationClient;
import ak.dev.nibras.app.moderation.image.ImageScoreResult;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.Set;

/**
 * Adapter that puts the repository's existing image scorer ({@link ImageModerationClient}, {@code /v1/score}
 * → {@code nsfw}) behind {@link SafetyClassifier} as category SEXUAL. Behaviour of the client is unchanged.
 *
 * <p>This is the spec's "first model" slot ("OpenNSFW2"). The repository's scorer is a fine-tuned ViT NSFW
 * detector, not OpenNSFW2 — the code names it for what it is. Anything that serves the same {@code /v1/score}
 * contract (including an OpenNSFW2 wrapper) can sit behind it; fusion only needs a SEXUAL score.</p>
 */
@Component
@RequiredArgsConstructor
public class FirstModelClassifier implements SafetyClassifier {

    public static final String NAME = "image-scorer";

    private final ImageModerationClient client;

    @Override public String modelName() { return NAME; }

    /** Last model version the scorer reported (for rows scored by the synchronous gate). */
    public String modelVersion() { return client.stats().modelVersion(); }

    @Override public Set<Category> categories() { return Set.of(Category.SEXUAL); }

    @Override
    public ClassifierResult classifyImage(ImageInput image, Set<Category> wanted) {
        long t0 = System.currentTimeMillis();
        ImageScoreResult r = client.score(image.bytes(), Duration.ofSeconds(10));
        return new ClassifierResult(NAME, r.modelVersion() == null ? "unknown" : r.modelVersion(), null,
                Map.of(Category.SEXUAL, r.nsfw()), Math.max(0, System.currentTimeMillis() - t0),
                Map.of("normal", r.normal(), "inferenceMs", r.inferenceMs()));
    }
}
