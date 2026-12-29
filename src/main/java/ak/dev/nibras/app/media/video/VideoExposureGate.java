package ak.dev.nibras.app.media.video;

import java.util.UUID;

/**
 * THE moderation hook (spec §10.2 / acceptance #20): processing status is separate from moderation status — a rendition
 * may exist and still must not be public until the owning content is approved and visible.
 *
 * <p>The media proxy asks this gate before serving any {@code videos/{id}/…} key, and the ACTIVE-mode bridge asks it before
 * publishing renditions into the legacy {@code media_renditions} model. The default implementation allows everything,
 * which is today's behaviour: nothing in the platform yet holds a video asset back. A moderation module replaces it by
 * declaring its own bean — it is {@code @ConditionalOnMissingBean} — returning {@code false} for held / rejected assets.</p>
 */
public interface VideoExposureGate {

    /** @return true when files of this video may be served to the public */
    boolean isPublic(UUID videoId);
}
