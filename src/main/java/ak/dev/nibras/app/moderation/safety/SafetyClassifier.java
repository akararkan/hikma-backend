package ak.dev.nibras.app.moderation.safety;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * A model that scores images for one or more {@link Category categories} (spec §4.1). Implementations throw
 * {@link ak.dev.nibras.app.moderation.client.InferenceUnavailableException} when the model is down (callers must
 * never read that as "clean") and {@link ak.dev.nibras.app.moderation.image.ImageUnscorableException} when the
 * input itself cannot be decoded.
 */
public interface SafetyClassifier {

    String modelName();

    Set<Category> categories();

    ClassifierResult classifyImage(ImageInput image, Set<Category> wanted);

    default List<ClassifierResult> classifyImages(List<ImageInput> images, Set<Category> wanted) {
        List<ClassifierResult> out = new ArrayList<>(images.size());
        for (ImageInput i : images) out.add(classifyImage(i, wanted));
        return out;
    }
}
