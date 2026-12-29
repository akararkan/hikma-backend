package ak.dev.nibras.app.feed.core;

import ak.dev.nibras.app.feed.core.SocialModels.CommentCandidate;
import ak.dev.nibras.app.feed.core.SocialModels.CommentSignals;
import ak.dev.nibras.app.feed.core.SocialModels.FeaturedComment;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Featured-comment scoring (§5.3) and selection (§5.2), pure and deterministic.
 *
 * <pre>
 * CommentQuality = a1 * substantive_length_score
 *                + a2 * replies_received_norm
 *                + a3 * likes_received_norm
 *                + a4 * author_engaged
 *                + a5 * language_match
 *                - a6 * spam_risk
 *                - a7 * toxicity_risk
 * </pre>
 */
public final class CommentPolicy {

    private CommentPolicy() { }

    public static final double A1_LENGTH = 0.35, A2_REPLIES = 0.15, A3_LIKES = 0.15,
            A4_AUTHOR_ENGAGED = 0.15, A5_LANGUAGE = 0.10, A6_SPAM = 0.60, A7_TOXICITY = 0.80;

    /** Minimum quality for a NON-social (community) comment to be featured. */
    public static final double COMMUNITY_MIN_QUALITY = 0.30;
    public static final int MAX_FEATURED = 2;

    public static double quality(CommentSignals s) {
        double q = A1_LENGTH * lengthScore(s.textLength())
                + A2_REPLIES * norm(s.replies(), 10)
                + A3_LIKES * norm(s.likes(), 50)
                + A4_AUTHOR_ENGAGED * (s.authorEngaged() ? 1 : 0)
                + A5_LANGUAGE * (s.languageMatch() ? 1 : 0)
                - A6_SPAM * clamp(s.spamRisk())
                - A7_TOXICITY * clamp(s.toxicityRisk());
        return Math.max(0, q);
    }

    /**
     * Substantive length: too short is noise (0 below 12 chars), a full sentence or two
     * scores 1, and very long walls of text taper (padding is not substance).
     */
    static double lengthScore(int chars) {
        if (chars < 12) return 0;
        if (chars < 60) return (chars - 12) / 48.0;
        if (chars <= 500) return 1.0;
        if (chars >= 2000) return 0.5;
        return 1.0 - 0.5 * ((chars - 500) / 1500.0);
    }

    private static double norm(int n, int cap) {
        return Math.min(1.0, Math.log1p(Math.max(0, n)) / Math.log1p(cap));
    }

    private static double clamp(double v) { return v < 0 ? 0 : (v > 1 ? 1 : v); }

    /**
     * §5.2 priority: social comments (up to two, from different friends) → the post
     * author's pinned comment or top reply → best community comment above the minimum
     * quality → nothing. Candidates MUST already satisfy §5.1 eligibility.
     */
    public static List<FeaturedComment> select(List<CommentCandidate> candidates, UUID viewerId) {
        if (candidates == null || candidates.isEmpty()) return List.of();

        // The viewer's own comment appears in the thread, never as social context (§5.1).
        List<CommentCandidate> pool = candidates.stream()
                .filter(c -> viewerId == null || !viewerId.equals(c.authorId()))
                .toList();

        // 1) social comments
        List<CommentCandidate> social = pool.stream().filter(CommentCandidate::isSocial)
                .sorted(Comparator
                        .comparingDouble((CommentCandidate c) -> c.socialActor().strength()).reversed()
                        // language only breaks ties between similar quality; a close friend always wins
                        .thenComparing(Comparator.comparingDouble((CommentCandidate c) -> c.quality()
                                + (c.languageMatch() ? 0.05 : 0)).reversed())
                        .thenComparing(CommentCandidate::createdAt, Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
        List<FeaturedComment> out = new ArrayList<>(MAX_FEATURED);
        Set<UUID> friends = new HashSet<>();
        for (CommentCandidate c : social) {
            if (out.size() >= MAX_FEATURED) break;
            if (friends.add(c.authorId())) out.add(new FeaturedComment(c, true, "SOCIAL_COMMENT"));
        }
        if (!out.isEmpty()) return out;

        // 2) the post author's pinned comment, else their top reply
        List<CommentCandidate> byAuthor = pool.stream()
                .filter(c -> c.pinnedByAuthor() || c.byPostAuthor())
                .sorted(Comparator
                        .comparing(CommentCandidate::pinnedByAuthor).reversed()
                        .thenComparing(Comparator.comparingDouble(CommentCandidate::quality).reversed()))
                .toList();
        if (!byAuthor.isEmpty()) {
            CommentCandidate c = byAuthor.get(0);
            return List.of(new FeaturedComment(c, false, c.pinnedByAuthor() ? "AUTHOR_PINNED" : "AUTHOR_REPLY"));
        }

        // 3) top community comment above the quality floor, preferring the viewer's language
        return pool.stream()
                .filter(c -> c.quality() >= COMMUNITY_MIN_QUALITY)
                .max(Comparator
                        .comparingDouble((CommentCandidate c) -> c.quality() + (c.languageMatch() ? 0.05 : 0))
                        .thenComparing(CommentCandidate::createdAt, Comparator.nullsFirst(Comparator.naturalOrder())))
                .map(c -> List.of(new FeaturedComment(c, false, "TOP_COMMUNITY")))
                .orElse(List.of());
    }
}
