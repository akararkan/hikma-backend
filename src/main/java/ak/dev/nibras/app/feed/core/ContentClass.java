package ak.dev.nibras.app.feed.core;

/** Lifecycle class of a post — selects its freshness half-life and social window (§11). */
public enum ContentClass {
    BREAKING, DISCUSSION, GENERAL, REEL, RESEARCH, EVERGREEN
}
