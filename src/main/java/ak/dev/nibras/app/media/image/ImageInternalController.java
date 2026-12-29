package ak.dev.nibras.app.media.image;

import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.media.image.ImageModel.Lane;
import ak.dev.nibras.app.media.image.ImageModel.Status;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.EnumSet;
import java.util.Map;
import java.util.UUID;

/**
 * Worker → API internal contract (spec §2: "the API owns database state; the worker owns pixel
 * processing"). Only the exactly-once claim lives here; results travel on the queue.
 * Guarded by a shared secret ({@code nibras.images.internal-token}); empty token = endpoint disabled.
 */
@RestController
@RequestMapping("/api/internal/media/images")
public class ImageInternalController {

    private final ImageStore store;
    private final ImageOptimizationProperties props;

    public ImageInternalController(ImageStore store, ImageOptimizationProperties props) {
        this.store = store; this.props = props;
    }

    public record ClaimRequest(UUID imageId, String lane, Integer processingVersion, String configHash, String workerId) { }

    /**
     * {@code claimed:true} → this worker owns the job and must process it. {@code false} → another worker has it, or
     * it is already finished; acknowledge the message and do nothing (acceptance #10: one run, however often delivered).
     */
    @PostMapping("/claim")
    public Map<String, Object> claim(@RequestHeader(value = "X-Internal-Token", required = false) String token,
                                     @RequestBody ClaimRequest req) {
        requireToken(token);
        var row = store.find(req.imageId()).orElse(null);
        if (row == null) return Map.of("claimed", false, "reason", "UNKNOWN_IMAGE");
        if (row.status() == Status.REJECTED) return Map.of("claimed", false, "reason", "REJECTED");
        int version = req.processingVersion() == null ? row.processingVersion() : req.processingVersion();
        String cfg = req.configHash() == null ? row.configHash() : req.configHash();
        if (version != row.processingVersion() || !cfg.equals(row.configHash())) {
            return Map.of("claimed", false, "reason", "STALE_VERSION");      // a newer version superseded this message
        }
        Lane lane = Lane.valueOf(req.lane().toUpperCase());
        store.ensureJob(row.id(), lane, version, cfg);
        boolean won = store.claim(row.id(), lane, version, cfg, req.workerId() == null ? "worker" : req.workerId(),
                props.getClaimTimeoutSeconds());
        if (won) {
            // UPLOADED/VALIDATING → PROCESSING. A READY image whose ENHANCE lane starts stays READY.
            store.cas(row.id(), EnumSet.of(Status.UPLOADED, Status.VALIDATING, Status.PARTIAL, Status.FAILED), Status.PROCESSING, null, null, 0);
        }
        return Map.of("claimed", won, "reason", won ? "OK" : "ALREADY_HANDLED");
    }

    private void requireToken(String token) {
        String expected = props.getInternalToken();
        boolean ok = expected != null && !expected.isBlank() && token != null
                && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8));
        if (!ok) throw new ForbiddenException("Forbidden.", "INTERNAL_TOKEN_INVALID");
    }
}
