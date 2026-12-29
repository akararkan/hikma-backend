package ak.dev.nibras.app.feed.api;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.social.SocialActivityBackfill;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/** Operator view of the personalized feed (spec §25): effective configuration, health guardrails and the backfill. */
@RestController
@RequestMapping("/api/v1/admin/feed/v2")
@PreAuthorize("hasRole('ADMIN')")
public class FeedAdminController {

    private final FeedProperties props;
    private final FeedMetricsService metrics;
    private final SocialActivityBackfill backfill;

    public FeedAdminController(FeedProperties props, FeedMetricsService metrics, SocialActivityBackfill backfill) {
        this.props = props; this.metrics = metrics; this.backfill = backfill;
    }

    /** Every weight, threshold and percentage in effect — they are hypotheses to tune, so they are visible. */
    @GetMapping("/config")
    public Map<String, Object> config() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", props.isEnabled());
        m.put("social", props.getSocial());
        m.put("ranking", props.getRanking());
        m.put("mix", props.getMix());
        m.put("session", props.getSession());
        m.put("reels", props.getReels());
        m.put("trending", props.getTrending());
        m.put("note", "Set app.feed.* in application.yaml (or environment) to change these; they are initial hypotheses (spec rule 6).");
        return m;
    }

    @GetMapping("/metrics")
    public Map<String, Object> metrics(@RequestParam(defaultValue = "24") int hours) { return metrics.summary(hours); }

    /** Import recent likes / comments / shares that predate the feed hooks. Idempotent. */
    @PostMapping("/backfill")
    @PreAuthorize("hasRole('ADMIN')")
    public SocialActivityBackfill.Result backfill(@RequestParam(defaultValue = "7") int days, @RequestParam(defaultValue = "5000") int limit) {
        return backfill.run(days, limit);
    }
}
