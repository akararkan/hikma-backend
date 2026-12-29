package ak.dev.nibras.app.feed.core;

/**
 * The reaction picker (spec §4.3). Nibras is "academic, not entertainment": the set is small and has no emoji faces
 * (and no yellow anywhere in the palette). {@code LIKE} is the default tap and the only type the legacy toggle
 * endpoint produces; the others are chosen from the long-press picker. The final set is a product decision —
 * adding one is an enum value plus a CHECK constraint, nothing else.
 */
public enum FeedReactionType {
    LIKE, LOVE, INSIGHT, SUPPORT;

    public static FeedReactionType parse(String s) {
        if (s == null) return null;
        try { return valueOf(s.trim().toUpperCase()); } catch (IllegalArgumentException e) { return null; }
    }
}
