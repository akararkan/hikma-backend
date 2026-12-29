package ak.dev.nibras.app.media.video;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Hot-video promotion (spec §4.3 / §6): once the quality-first H.264 renditions exist, a video whose view count crossed
 * {@code promotion.av1-view-threshold} gets an AV1 rendition in the lowest-priority lane — kept only if it passes the SAME
 * quality targets and is clearly smaller (see {@link RungEncoder#encodeAv1}). Off by default.
 *
 * <p>The view counter is {@code media_videos.view_count}, bumped by {@link VideoService#recordView}, which the post and Reel
 * view events reach through {@link VideoViewRelay}. A video that crosses the threshold is scheduled immediately by that
 * path; this sweeper catches the ones that were already past it when promotion was switched on.</p>
 */
@Slf4j
@Component
public class VideoPromotionJob {

    private final VideoStore store;
    private final VideoService videos;
    private final VideoProperties props;

    public VideoPromotionJob(VideoStore store, VideoService videos, VideoProperties props) {
        this.store = store; this.videos = videos; this.props = props;
    }

    @Scheduled(initialDelayString = "${nibras.video.promotion-initial-ms:300000}", fixedDelayString = "${nibras.video.promotion-interval-ms:600000}")
    public void run() {
        if (props.off() || !props.getPromotion().isEnabled()) return;
        try {
            for (VideoRow row : store.promotionCandidates(props.getPromotion().getAv1ViewThreshold(), props.getPromotion().getBatchSize())) {
                videos.schedulePromotion(row);        // atomic: a promotion the view trigger already scheduled is skipped
            }
        } catch (Exception e) {
            log.warn("[VIDEO-PROMO] failed: {}", e.getMessage());
        }
    }
}
