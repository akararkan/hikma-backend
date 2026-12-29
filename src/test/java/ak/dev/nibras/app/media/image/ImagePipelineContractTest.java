package ak.dev.nibras.app.media.image;

import ak.dev.nibras.app.media.dto.MediaVariants;
import ak.dev.nibras.app.media.entity.MediaRendition;
import ak.dev.nibras.app.media.image.ImageModel.AliasRef;
import ak.dev.nibras.app.media.image.ImageModel.Format;
import ak.dev.nibras.app.media.image.ImageModel.Lane;
import ak.dev.nibras.app.media.image.ImageModel.Status;
import ak.dev.nibras.app.media.image.ImageModel.Variant;
import ak.dev.nibras.app.media.image.ImageModel.VariantResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The pipeline's rules that live on the Java side: state machine, keys, config identity, client keys (spec §8, §9.2, §9.5). */
class ImagePipelineContractTest {

    private static VariantResult v(String variant, String format) {
        return new VariantResult(variant, format, "image/" + format, 100, 100, 1000, 70, false, 4, "ssimulacra2",
                BigDecimal.valueOf(72), false, null, "images/x/v1/" + variant + "." + format, 10);
    }

    // ── state machine (§9.2) ─────────────────────────────────────────────────

    @Test @DisplayName("§9.3 the FAST lane makes an image displayable once thumb, medium and large exist — before AVIF")
    void fastLaneMakesItReady() {
        var onlyThumb = List.of(v("THUMB", "webp"));
        assertThat(ImageResultPolicy.next(Status.PROCESSING, Lane.FAST, "OK", onlyThumb)).contains(Status.PARTIAL);
        var fast = List.of(v("THUMB", "webp"), v("MEDIUM", "webp"), v("MEDIUM", "jpeg"), v("LARGE", "webp"));
        assertThat(ImageResultPolicy.next(Status.PROCESSING, Lane.FAST, "OK", fast)).contains(Status.READY);
        assertThat(Status.READY.displayable()).isTrue();
        assertThat(Status.PARTIAL.displayable()).isTrue();
        assertThat(Status.PROCESSING.displayable()).isFalse();
    }

    @Test @DisplayName("a weak or failed ENHANCE report never takes a READY image away")
    void readyIsNeverDowngraded() {
        var fast = List.of(v("THUMB", "webp"), v("MEDIUM", "webp"), v("LARGE", "webp"));
        assertThat(ImageResultPolicy.next(Status.READY, Lane.ENHANCE, "FAILED", fast)).contains(Status.READY);
        assertThat(ImageResultPolicy.next(Status.READY, Lane.ENHANCE, "PARTIAL", fast)).contains(Status.READY);
    }

    @Test @DisplayName("#12 REJECTED is permanent: terminal, never moves again")
    void rejectedIsTerminal() {
        assertThat(Status.REJECTED.next()).isEmpty();
        assertThat(ImageResultPolicy.next(Status.PROCESSING, Lane.FAST, "REJECTED", List.of())).contains(Status.REJECTED);
        assertThat(ImageResultPolicy.next(Status.REJECTED, Lane.FAST, "OK", List.of(v("THUMB", "webp")))).isEmpty();
        assertThat(Status.UPLOADED.canMoveTo(Status.REJECTED)).isTrue();
    }

    @Test @DisplayName("a failed FAST lane with nothing displayable is FAILED; PARTIAL can recover to READY")
    void failureAndRecovery() {
        assertThat(ImageResultPolicy.next(Status.PROCESSING, Lane.FAST, "FAILED", List.of())).contains(Status.FAILED);
        assertThat(Status.FAILED.canMoveTo(Status.PROCESSING)).isTrue();     // manual / scheduled retry
        assertThat(Status.PARTIAL.canMoveTo(Status.READY)).isTrue();         // PARTIAL → READY after retry
        assertThat(ImageResultPolicy.next(Status.PARTIAL, Lane.FAST, "OK",
                List.of(v("THUMB", "webp"), v("MEDIUM", "webp"), v("LARGE", "webp")))).contains(Status.READY);
    }

    @Test @DisplayName("an unknown result status is ignored, not guessed")
    void unknownStatus() {
        assertThat(ImageResultPolicy.next(Status.PROCESSING, Lane.FAST, "WAT", List.of())).isEmpty();
        assertThat(ImageResultPolicy.next(Status.PROCESSING, Lane.FAST, null, List.of())).isEmpty();
    }

    // ── storage keys (§8) ────────────────────────────────────────────────────

    @Test @DisplayName("§8 key layout: private originals by date + hash, public derived files by version")
    void keys() {
        UUID id = UUID.fromString("11111111-2222-3333-4444-555555555555");
        ZonedDateTime t = ZonedDateTime.of(2026, 12, 9, 10, 0, 0, 0, ZoneOffset.UTC);
        String sha = "ab".repeat(32);
        assertThat(ImageKeys.originalKey(id, sha, "JPG", t)).isEqualTo("originals/2026/12/" + id + "/" + sha + ".jpg");
        assertThat(ImageKeys.originalKey(id, null, "png", t)).isEqualTo("originals/2026/12/" + id + "/source.png");
        assertThat(ImageKeys.variantKey(id, 3, Variant.MEDIUM, Format.AVIF)).isEqualTo("images/" + id + "/v3/medium.avif");
        assertThat(ImageKeys.variantKey(id, 1, Variant.THUMB2X, Format.WEBP)).isEqualTo("images/" + id + "/v1/thumb@2x.webp");
        assertThat(ImageKeys.variantKey(id, 2, Variant.SHARE, Format.JPEG)).isEqualTo("images/" + id + "/v2/share.jpg");
        assertThat(ImageKeys.isOriginal(ImageKeys.originalKey(id, sha, "jpg", t))).isTrue();
        assertThat(ImageKeys.isOriginal(ImageKeys.variantKey(id, 1, Variant.FULL, Format.WEBP))).isFalse();
        // a new version never overwrites an old key
        assertThat(ImageKeys.variantKey(id, 1, Variant.FULL, Format.WEBP)).isNotEqualTo(ImageKeys.variantKey(id, 2, Variant.FULL, Format.WEBP));
    }

    @Test @DisplayName("file extensions are an allow-list: a hostile name can never inject a path")
    void extensionsAreSafe() {
        UUID id = UUID.randomUUID();
        ZonedDateTime t = ZonedDateTime.now(ZoneOffset.UTC);
        assertThat(ImageKeys.originalKey(id, "x", "../../etc/passwd", t)).endsWith("/x.bin").doesNotContain("..");
        assertThat(ImageKeys.originalKey(id, "x", "php", t)).endsWith(".bin");
        assertThat(ImageOptimizationService.extensionOf("holiday.JPG", null)).isEqualTo("JPG");
        assertThat(ImageOptimizationService.extensionOf(null, "image/avif")).isEqualTo("avif");
        assertThat(ImageOptimizationService.extensionOf("noext", "image/png")).isEqualTo("png");
    }

    // ── job identity (§9.5) ──────────────────────────────────────────────────

    @Test @DisplayName("§9.5 config hash: stable, and it changes exactly when OUTPUT-relevant settings change")
    void configHash() {
        ImageOptimizationProperties a = new ImageOptimizationProperties();
        ImageOptimizationProperties b = new ImageOptimizationProperties();
        assertThat(a.configHash()).isEqualTo(b.configHash()).hasSize(16);
        b.getQuality().getAvif().setStart(48);
        assertThat(b.configHash()).isNotEqualTo(a.configHash());
        ImageOptimizationProperties c = new ImageOptimizationProperties();
        c.setProcessingVersion(2);
        assertThat(c.configHash()).isNotEqualTo(a.configHash());
        // operational knobs do not re-process the library
        ImageOptimizationProperties d = new ImageOptimizationProperties();
        d.getConcurrency().setFastLaneWorkers(8);
        d.getRetry().setMaxAttempts(9);
        d.getLimits().setJobTimeoutSeconds(120);
        assertThat(d.configHash()).isEqualTo(a.configHash());
    }

    @Test @DisplayName("§14.3 rollout is sticky per owner and OFF disables everything")
    void rollout() {
        ImageOptimizationProperties p = new ImageOptimizationProperties();
        UUID u = UUID.randomUUID();
        assertThat(p.inRollout(u)).isFalse();                 // default OFF
        p.setMode("SHADOW");
        assertThat(p.inRollout(u)).isTrue();
        p.setRolloutPercent(0);
        assertThat(p.inRollout(u)).isFalse();
        p.setRolloutPercent(50);
        assertThat(p.inRollout(u)).isEqualTo(p.inRollout(u));  // sticky
        long in = java.util.stream.IntStream.range(0, 2000).filter(i -> p.inRollout(UUID.randomUUID())).count();
        assertThat(in).isBetween(800L, 1200L);                 // ≈ 50 %
        assertThat(p.shadow()).isTrue();
        assertThat(p.active()).isFalse();
    }

    @Test @DisplayName("the worker receives every value that shapes its output, from Spring's single source of truth")
    void workerConfigCarriesEverything() {
        Map<String, Object> cfg = new ImageOptimizationProperties().workerConfig();
        assertThat(cfg).containsKeys("processingVersion", "configHash", "limits", "quality", "variants");
        @SuppressWarnings("unchecked") Map<String, Object> q = (Map<String, Object>) cfg.get("quality");
        assertThat(q).containsKeys("metric", "maxIterations", "noGainThreshold", "keepSecondFormatThreshold", "avif", "webp", "jpeg", "targets");
        assertThat(new ImageOptimizationProperties().backoffFor(1)).isEqualTo(5);
        assertThat(new ImageOptimizationProperties().backoffFor(99)).isEqualTo(1800);   // last entry repeats
    }

    // ── client contract (§13.1, additive) ────────────────────────────────────

    @Test @DisplayName("optimized renditions surface under NEW opt* keys and never collide with the legacy feed/full/thumb keys")
    void clientKeys() {
        UUID id = UUID.randomUUID();
        List<MediaRendition> rows = new ArrayList<>();
        for (String label : List.of("jpeg_1080", "webp_1080", "thumb_320", "img_medium_avif", "img_medium_webp",
                "img_medium_jpeg", "img_thumb2x_webp", "img_share_jpeg", "img_large_avif")) {
            rows.add(MediaRendition.builder().id(new MediaRendition.MediaRenditionId(id, label)).url("/api/v1/media/" + label).build());
        }
        Map<String, String> m = MediaVariants.toClientMap(rows);
        assertThat(m).containsKeys("feed", "feedWebp", "thumb")                                   // legacy untouched
                .containsKeys("optMediumAvif", "optMediumWebp", "optMediumJpeg", "optThumb2xWebp", "optShareJpeg", "optLargeAvif");
        assertThat(m.get("feed")).endsWith("jpeg_1080");
        assertThat(MediaVariants.optimizedKey("img_full_webp")).isEqualTo("optFullWebp");
        assertThat(MediaVariants.optimizedKey("jpeg_1080")).isNull();
        assertThat(MediaVariants.optimizedKey("img_bad")).isNull();
    }

    @Test @DisplayName("§5 collapsed variants are aliases: no bytes of their own")
    void aliasShape() {
        VariantResult alias = new VariantResult("FULL", "webp", "image/webp", 500, 400, 12_000, null, false, null, null, null,
                false, new AliasRef("LARGE", "webp"), "images/x/v1/large.webp", null);
        assertThat(alias.aliasOf().variant()).isEqualTo("LARGE");
        assertThat(alias.storageKey()).isEqualTo("images/x/v1/large.webp");   // the same object — nothing new was stored
    }
}
