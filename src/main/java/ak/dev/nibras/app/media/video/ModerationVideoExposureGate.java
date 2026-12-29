package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.moderation.safety.MediaHoldService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Binds the video pipeline's exposure gate ({@link VideoExposureGate}) to the platform's moderation hold: a video the
 * second-opinion moderation layer is holding (HELD / REJECTED, or PENDING on a surface that requires approval) is not
 * served and is not published into the legacy media model.
 *
 * <p>The hold service is keyed by asset id and recognises asset-scoped keys; a video's id IS its asset id, so asking it about
 * {@code media/{id}/x} is asking about the video. When the moderation layer is not enforcing, {@code isBlocked} answers
 * false without touching the database — the proxy hot path is unchanged and this gate is a no-op (today's behaviour).</p>
 */
@Component
public class ModerationVideoExposureGate implements VideoExposureGate {

    private final ObjectProvider<MediaHoldService> holds;

    public ModerationVideoExposureGate(ObjectProvider<MediaHoldService> holds) { this.holds = holds; }

    @Override
    public boolean isPublic(UUID videoId) {
        MediaHoldService h = holds.getIfAvailable();
        return h == null || !h.isBlocked("media/" + videoId + "/video");
    }
}
