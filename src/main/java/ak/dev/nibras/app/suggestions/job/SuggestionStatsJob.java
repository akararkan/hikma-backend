package ak.dev.nibras.app.suggestions.job;

import ak.dev.nibras.app.post.cassandra.entity.PostByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostCounterEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostCounterRepository;
import ak.dev.nibras.app.suggestions.data.SuggestionQueries;
import ak.dev.nibras.app.suggestions.rules.SuggestionRules;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Refreshes user_reach_stats, the numbers the Popular rules read (BRIEF §5.3, §7 "Nightly job"): followers (a live
 * count), posts in the last 30 days and engagement = (reactions + comments) per post / followers.
 *
 * <p>Only accounts that already have the minimum followers are measured (everyone else cannot be famous whatever their
 * posts do), so the Cassandra reads stay small. Accounts that fell under the minimum lose their row at the end of the
 * run, so they leave Popular at once. Runs every 6 hours off the hour, the same age as a cached suggestion list.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SuggestionStatsJob {

    static final int POSTS_SCAN = 200;

    private final SuggestionQueries q;
    private final PostByAuthorRepository posts;
    private final PostCounterRepository counters;

    @Scheduled(cron = "${nibras.suggestions.stats.cron:0 17 */6 * * *}", zone = "UTC")
    public void run() {
        Instant started = Instant.now();
        int measured = 0;
        try {
            List<SuggestionQueries.Counted> big = q.followerCounts((int) SuggestionRules.DEFAULT_POLICY.famous().minFollowers());
            Instant since = started.minus(Duration.ofDays(30));
            for (SuggestionQueries.Counted c : big) {
                try {
                    Measure m = measure(c.id(), c.count(), since);
                    q.saveStats(c.id(), c.count(), m.posts(), m.engagement());
                    measured++;
                } catch (Exception e) {
                    log.debug("[SUGGEST-STATS] one account skipped: {}", e.getClass().getSimpleName());
                }
            }
            int dropped = q.dropStaleStats(started);
            log.info("[SUGGEST-STATS] measured {} account(s), dropped {} stale row(s)", measured, dropped);
        } catch (Exception e) {
            log.warn("[SUGGEST-STATS] run failed: {}", e.getClass().getSimpleName());
        }
    }

    record Measure(int posts, double engagement) {}

    Measure measure(UUID author, long followers, Instant since) {
        List<UUID> recent = new ArrayList<>();
        for (PostByAuthorEntity p : posts.firstPage(author, POSTS_SCAN)) {
            if (p.getCreatedAt() != null && p.getCreatedAt().isAfter(since) && p.getPostId() != null) recent.add(p.getPostId());
        }
        return new Measure(recent.size(), engagement(recent, followers));
    }

    double engagement(List<UUID> postIds, long followers) {
        if (postIds.isEmpty() || followers <= 0) return 0;
        long interactions = 0;
        for (int i = 0; i < postIds.size(); i += 50) {
            for (PostCounterEntity c : counters.findAllByPostIdIn(postIds.subList(i, Math.min(postIds.size(), i + 50)))) {
                interactions += nz(c.getReactionCount()) + nz(c.getCommentCount());
            }
        }
        return ((double) interactions / postIds.size()) / followers;
    }

    private static long nz(Long v) { return v == null ? 0 : Math.max(0, v); }
}
