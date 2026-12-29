package ak.dev.nibras.app.media.image;

import ak.dev.nibras.app.media.image.ImageModel.AliasRef;
import ak.dev.nibras.app.media.image.ImageModel.Analysis;
import ak.dev.nibras.app.media.image.ImageModel.JobError;
import ak.dev.nibras.app.media.image.ImageModel.ResultMessage;
import ak.dev.nibras.app.media.image.ImageModel.Status;
import ak.dev.nibras.app.media.image.ImageModel.VariantResult;
import ak.dev.nibras.app.media.image.ImageStore.ImageRow;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/** Builders shared by the image pipeline's Java tests. */
final class ImageTestSupport {
    private ImageTestSupport() { }

    static VariantResult variant(String variant, String format) {
        return new VariantResult(variant, format, "image/" + (format.equals("jpeg") ? "jpeg" : format), 640, 480, 12_345,
                70, false, 4, "ssim", BigDecimal.valueOf(96.5), false, null,
                "images/x/v1/" + variant.toLowerCase() + "." + format, 12);
    }

    static VariantResult alias(String variant, String ownerVariant, String format) {
        return new VariantResult(variant, format, "image/" + format, 640, 480, 12_345, 70, false, 4, "ssim",
                BigDecimal.valueOf(96.5), false, new AliasRef(ownerVariant, format),
                "images/x/v1/" + ownerVariant.toLowerCase() + "." + format, 0);
    }

    static List<VariantResult> fastSet() {
        return List.of(variant("THUMB", "webp"), variant("MEDIUM", "webp"), variant("MEDIUM", "jpeg"), variant("LARGE", "webp"));
    }

    static List<VariantResult> enhanceSet() {
        return List.of(variant("SMALL", "webp"), variant("FULL", "webp"), variant("SHARE", "jpeg"));
    }

    static ResultMessage ok(UUID id, String lane, int version, String cfg, List<VariantResult> vs) {
        Analysis a = new Analysis("jpeg", "image/jpeg", 1600, 1200, false, false, "PHOTO",
                new ImageModel.Placeholder("thumbhash", "AAAA", "#002147"), 42L, 1, "a".repeat(64), 99_000L);
        return new ResultMessage(id, lane, version, cfg, "OK", a, vs, null, null, "w1");
    }

    static ResultMessage withStatus(UUID id, String lane, int version, String cfg, String status, String code) {
        return new ResultMessage(id, lane, version, cfg, status, null, List.of(), new JobError(code, "msg", "REJECTED".equals(status)), null, "w1");
    }

    static ImageRow row(UUID id, Status status, int version, String cfg, int attempts) {
        return new ImageRow(id, UUID.randomUUID(), "POST_MEDIA", "UPLOAD", "originals/x", null, 1000L, "jpeg", "image/jpeg",
                1600, 1200, false, false, "PHOTO", null, null, null, null, null, status, version, cfg, null, null, attempts,
                null, null);
    }
}
