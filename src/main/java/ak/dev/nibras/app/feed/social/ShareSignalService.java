package ak.dev.nibras.app.feed.social;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.service.AuthorAffinityService;
import ak.dev.nibras.app.post.cassandra.service.CassandraShareService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.UUID;

/**
 * Counts a post that is sent in a message, or put on a story, as a SHARE signal for the feed (docs/feed-tabs/BACKEND.md).
 *
 * <p>A counted share is exactly what an explicit share already is: {@link CassandraShareService#recordShare} writes the share
 * row, moves the public share counter the ranking reads ({@code shareCount} → {@code pShare}), tells the author, adds creator
 * affinity, and writes the {@code SHARE} action that friend-activity stories and topic learning read.</p>
 *
 * <p>Spam safety: ONE counted share per person, per post, per kind, per day (the primary key of {@code post_share_signals}); a
 * person's counted shares per day are capped ({@code app.feed.shares.max-per-user-per-day}); your own post, a post that is
 * not live, and anything but a post or a reel never count. Everything is best effort and never fails the message or the event
 * that caused it. The kind weight ({@code app.feed.shares.message-weight} / {@code story-weight}, 1.0 = an ordinary share)
 * scales the creator affinity the share gives; 0 turns the kind off.</p>
 */
@Slf4j
@Component
public class ShareSignalService {

    public enum Kind { MESSAGE, STORY }

    private final NamedParameterJdbcTemplate jdbc;
    private final PostByIdRepository posts;
    private final CassandraShareService shares;
    private final AuthorAffinityService affinity;
    private final FeedProperties props;

    public ShareSignalService(NamedParameterJdbcTemplate jdbc, PostByIdRepository posts, CassandraShareService shares,
                              AuthorAffinityService affinity, FeedProperties props) {
        this.jdbc = jdbc; this.posts = posts; this.shares = shares; this.affinity = affinity; this.props = props;
    }

    /** A share card for a post or reel was sent in a chat (direct or group). */
    public boolean messageShared(UUID sender, String contentType, UUID contentId) {
        return isPostOrReel(contentType) && record(sender, contentId, Kind.MESSAGE);
    }

    /** A post or reel was put on the sender's story (the client reports it with the share event). */
    public boolean storyShared(UUID sender, String contentType, UUID contentId) {
        return isPostOrReel(contentType) && record(sender, contentId, Kind.STORY);
    }

    /** @return true when this call counted a new share */
    public boolean record(UUID actor, UUID postId, Kind kind) {
        FeedProperties.Shares cfg = props.getShares();
        if (!cfg.isEnabled() || actor == null || postId == null) return false;
        double weight = kind == Kind.MESSAGE ? cfg.getMessageWeight() : cfg.getStoryWeight();
        if (weight <= 0) return false;
        try {
            PostByIdEntity p = posts.findById(postId).orElse(null);
            if (p == null || actor.equals(p.getAuthorId())) return false;
            String st = p.getStatus();
            if (st != null && !"PUBLISHED".equalsIgnoreCase(st)) return false;           // deleted, held, removed: nothing to count
            LocalDate day = LocalDate.now(ZoneOffset.UTC);
            Integer today = jdbc.queryForObject("SELECT count(*) FROM post_share_signals WHERE actor_id = :a AND day = :d",
                    new MapSqlParameterSource("a", actor).addValue("d", java.sql.Date.valueOf(day)), Integer.class);
            if (today != null && today >= Math.max(1, cfg.getMaxPerUserPerDay())) return false;
            int inserted = jdbc.update("""
                    INSERT INTO post_share_signals (actor_id, day, post_id, kind) VALUES (:a, :d, :p, :k)
                    ON CONFLICT DO NOTHING
                    """, new MapSqlParameterSource("a", actor).addValue("d", java.sql.Date.valueOf(day))
                    .addValue("p", postId).addValue("k", kind.name()));
            if (inserted == 0) return false;                                              // already counted today
            shares.recordShare(postId, actor, null);
            long extra = Math.round(AuthorAffinityService.WEIGHT_SHARE * weight) - AuthorAffinityService.WEIGHT_SHARE;
            if (extra != 0) affinity.recordForPost(actor, postId, extra);
            return true;
        } catch (Exception e) {
            log.debug("[SHARE-SIGNAL] {} share of {} not counted: {}", kind, postId, e.getMessage());
            return false;
        }
    }

    private static boolean isPostOrReel(String type) {
        if (type == null) return false;
        String t = type.trim().toUpperCase(Locale.ROOT);
        return t.equals("POST") || t.equals("REEL");
    }
}
