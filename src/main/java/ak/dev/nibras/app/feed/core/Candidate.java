package ak.dev.nibras.app.feed.core;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * One scored story candidate, as seen by the composer. Immutable; the
 * composer never mutates candidates, it only picks and orders them.
 *
 * @param category            which soft-target bucket (§16) this candidate counts toward
 * @param score               final ranking value including social boost
 * @param scoreWithoutSocial  value if the friend activity is stripped (used when a story
 *                            is demoted because the social-slot budget is spent)
 * @param independentlyRelevant passes the relevance/quality floors WITHOUT friend activity,
 *                            so it may be shown as an ordinary post if demoted (§3.7)
 */
public record Candidate(UUID postId,
                        UUID authorId,
                        Integer topicId,
                        String format,
                        Category category,
                        StoryType storyType,
                        List<UUID> headlineActors,
                        double score,
                        double scoreWithoutSocial,
                        boolean independentlyRelevant,
                        Instant createdAt) {

    /** Soft-target composition buckets (§16 table). */
    public enum Category { FOLLOWED, FRIEND, INTEREST, REELS_UNIT, FRESH, TRENDING }

    public boolean isFriendStory() { return storyType != null && storyType.isFriendActivity(); }

    /** The same post as an ordinary recommendation: friend headline removed, score recomputed. */
    public Candidate demoted() {
        return new Candidate(postId, authorId, topicId, format, Category.INTEREST, StoryType.RECOMMENDED,
                List.of(), scoreWithoutSocial, scoreWithoutSocial, independentlyRelevant, createdAt);
    }

    public Candidate withScore(double s) {
        return new Candidate(postId, authorId, topicId, format, category, storyType, headlineActors,
                s, scoreWithoutSocial, independentlyRelevant, createdAt);
    }
}
