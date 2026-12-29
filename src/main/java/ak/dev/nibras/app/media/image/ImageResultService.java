package ak.dev.nibras.app.media.image;

import ak.dev.nibras.app.media.entity.MediaRendition;
import ak.dev.nibras.app.media.image.ImageModel.Lane;
import ak.dev.nibras.app.media.image.ImageModel.ResultMessage;
import ak.dev.nibras.app.media.image.ImageModel.Status;
import ak.dev.nibras.app.media.image.ImageModel.VariantResult;
import ak.dev.nibras.app.media.repository.MediaRenditionRepository;
import ak.dev.nibras.app.research.service.S3StorageService;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * Applies a worker's result (spec §9). Idempotent by construction: variants are upserted on their natural key and
 * the status moves only through {@link ImageResultPolicy}, so a duplicate or out-of-order message changes nothing.
 *
 * <p>In SHADOW mode the result is recorded and nothing else happens — clients keep being served the legacy files,
 * which is what lets the two be compared. In ACTIVE mode each stored variant is mirrored into
 * {@code media_renditions} (label {@code img_{variant}_{format}}), which is the table every existing DTO already
 * reads: no endpoint changes shape, new keys simply appear in {@code variants} ({@code optMediumAvif}, …).</p>
 */
@Slf4j
@Service
public class ImageResultService {

    private final ImageStore store;
    private final ImageOptimizationProperties props;
    private final MediaRenditionRepository renditions;
    private final S3StorageService storage;
    private final MeterRegistry meters;

    public ImageResultService(ImageStore store, ImageOptimizationProperties props, MediaRenditionRepository renditions,
                              S3StorageService storage, MeterRegistry meters) {
        this.store = store; this.props = props; this.renditions = renditions; this.storage = storage; this.meters = meters;
    }

    /** @return the image's status after the message, empty when the message was ignored (stale / unknown image). */
    @Transactional
    public Optional<Status> apply(ResultMessage msg) {
        if (msg == null || msg.imageId() == null || msg.lane() == null) return Optional.empty();
        var row = store.find(msg.imageId()).orElse(null);
        if (row == null) {
            log.debug("[IMAGE] result for unknown image {} ignored (deleted meanwhile?)", msg.imageId());
            return Optional.empty();
        }
        int version = msg.processingVersion() == null ? row.processingVersion() : msg.processingVersion();
        if (version < row.processingVersion()) {
            log.debug("[IMAGE] stale v{} result for {} (now v{}) ignored", version, row.id(), row.processingVersion());
            return Optional.empty();
        }
        Lane lane = Lane.valueOf(msg.lane().toUpperCase(Locale.ROOT));
        String cfg = msg.configHash() == null ? row.configHash() : msg.configHash();
        store.setAnalysis(row.id(), msg.analysis());

        String status = msg.status() == null ? "" : msg.status().toUpperCase(Locale.ROOT);
        if ("RETRY".equals(status)) {
            // A transient failure the worker is retrying itself: release the claim so the redelivery can take it.
            store.requeueJob(row.id(), lane, version, cfg, msg.error() == null ? "retry" : msg.error().code());
            meters.counter("images.result", "status", "retry", "lane", lane.name()).increment();
            return Optional.of(row.status());
        }
        if ("REJECTED".equals(status)) {
            String code = msg.error() == null ? "REJECTED" : msg.error().code();
            String text = msg.error() == null ? null : msg.error().message();
            store.cas(row.id(), EnumSet.complementOf(EnumSet.of(Status.REJECTED)), Status.REJECTED, code, text, 0);
            for (Lane l : Lane.values()) store.finishJob(row.id(), l, version, cfg, "REJECTED", code);
            meters.counter("images.result", "status", "rejected", "code", code == null ? "unknown" : code).increment();
            return Optional.of(Status.REJECTED);
        }
        if ("FAILED".equals(status)) {
            String code = msg.error() == null ? "FAILED" : msg.error().code();
            store.finishJob(row.id(), lane, version, cfg, "FAILED", code);
            Optional<Status> next = ImageResultPolicy.next(row.status(), lane, status, store.variants(row.id(), version).stream().map(ImageResultService::asResult).toList());
            next.ifPresent(n -> store.cas(row.id(), EnumSet.allOf(Status.class), n, code, msg.error() == null ? null : msg.error().message(), 0));
            meters.counter("images.result", "status", "failed", "code", code == null ? "unknown" : code).increment();
            return next;
        }

        store.upsertVariants(row.id(), version, lane, keysWhereExpected(row, version, msg.variants()));
        List<VariantResult> all = store.variants(row.id(), version).stream().map(ImageResultService::asResult).toList();
        Optional<Status> next = ImageResultPolicy.next(row.status(), lane, status, all);
        next.ifPresent(n -> store.cas(row.id(), EnumSet.allOf(Status.class), n, null, null, 0));
        if ("OK".equals(status)) store.finishJob(row.id(), lane, version, cfg, "DONE", null);
        else store.requeueJob(row.id(), lane, version, cfg, "partial");
        meters.counter("images.result", "status", status.toLowerCase(Locale.ROOT), "lane", lane.name()).increment();
        recordSavings(msg.variants());

        // Private chat photos are never mirrored into the public rendition table: their files are served only through
        // URLs the chat layer signs for a current member (ChatImageVariants), never by the public proxy / DTOs.
        boolean privateImage = ImageKeys.PRIVATE_CHAT_IMAGES_PREFIX.equals(ImageKeys.variantPrefixFor(row.surface()));
        if (props.active() && !privateImage && next.map(Status::displayable).orElse(false)) syncRenditions(row.id(), version);
        log.info("[IMAGE] {} {} lane={} → {} ({} variant(s) now stored)", row.id(), status, lane, next.orElse(row.status()), all.size());
        return next;
    }

    private ak.dev.nibras.app.media.service.MediaAssetStatusService assetStatus;
    private ak.dev.nibras.app.media.repository.MediaAssetRepository assets;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAssets(ak.dev.nibras.app.media.service.MediaAssetStatusService assetStatus,
                          ak.dev.nibras.app.media.repository.MediaAssetRepository assets) {
        this.assetStatus = assetStatus; this.assets = assets;
    }

    /**
     * BF3: an image uploaded through the presigned API has no legacy processing to flip its asset READY or record its
     * size; once its optimized files are served it is READY with the oriented dimensions, so posts can attach it and
     * cards reserve the right space. Assets the legacy pipeline already finished are left alone.
     */
    private void markAssetReady(UUID imageId, int version) {
        if (assetStatus == null || assets == null) return;
        try {
            var asset = assets.findById(imageId).orElse(null);
            if (asset == null || asset.getStatus() == ak.dev.nibras.app.media.enums.MediaStatus.READY) return;
            var row = store.find(imageId).orElse(null);
            long stored = store.variants(imageId, version).stream().filter(v -> v.aliasOfId() == null).mapToLong(ImageStore.StoredVariant::sizeBytes).sum();
            assetStatus.markReady(imageId, stored, row == null ? null : row.width(), row == null ? null : row.height(), null, null);
        } catch (RuntimeException e) {
            log.warn("[IMAGE] could not mark asset {} ready: {}", imageId, e.toString());
        }
    }

    /** Mirror stored variants into the legacy rendition table so existing DTOs pick them up (ACTIVE mode only). */
    @Transactional
    public int syncRenditions(UUID imageId, int version) {
        markAssetReady(imageId, version);
        int n = 0;
        for (ImageStore.StoredVariant v : store.variants(imageId, version)) {
            String label = "img_" + v.variant().toLowerCase(Locale.ROOT) + "_" + v.format();
            renditions.save(MediaRendition.builder()
                    .id(new MediaRendition.MediaRenditionId(imageId, label))
                    .objectKey(v.storageKey())
                    .url(storage.getPublicUrl(v.storageKey()))
                    .bytes(v.sizeBytes())
                    .width(v.width())
                    .height(v.height())
                    .mime(v.mime())
                    .build());
            n++;
        }
        return n;
    }

    /**
     * BF3: a result may only report keys under the prefix this image's surface owns — public {@code images/…} for
     * public surfaces, {@code chat-private/images/…} for chat photos. Anything else (a worker on an old contract
     * writing a chat photo publicly, a malformed message) is dropped and counted, never recorded.
     */
    List<VariantResult> keysWhereExpected(ImageStore.ImageRow row, int version, List<VariantResult> variants) {
        if (variants == null || variants.isEmpty()) return variants;
        String dir = ImageKeys.variantPrefixFor(row.surface());
        List<VariantResult> ok = new java.util.ArrayList<>(variants.size());
        for (VariantResult v : variants) {
            if (v.storageKey() != null && v.storageKey().startsWith(dir) && !v.storageKey().contains("..")) ok.add(v);
            else {
                meters.counter("images.result.key_rejected").increment();
                log.warn("[IMAGE] {} variant {}/{} reported outside {} — dropped", row.id(), v.variant(), v.format(), dir);
            }
        }
        return ok;
    }

    private void recordSavings(List<VariantResult> vs) {
        if (vs == null) return;
        for (VariantResult v : vs) {
            if (v.aliasOf() == null) {
                meters.counter("images.bytes.stored", "variant", v.variant().toLowerCase(Locale.ROOT), "format", v.format()).increment(v.sizeBytes());
                if (v.noGain()) meters.counter("images.no_gain", "variant", v.variant().toLowerCase(Locale.ROOT)).increment();
            } else {
                meters.counter("images.aliases").increment();
            }
        }
    }

    private static VariantResult asResult(ImageStore.StoredVariant v) {
        return new VariantResult(v.variant(), v.format(), v.mime(), v.width(), v.height(), v.sizeBytes(), v.quality(),
                v.lossless(), v.effort(), v.metric(), null, v.noGain(), null, v.storageKey(), null);
    }
}
