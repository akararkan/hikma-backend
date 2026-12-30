package ak.dev.nibras.app.activity.v2;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * The five Your Activity categories (docs/activity/ACTIVITY_API.md, decision 1). The ordinal is written into cursors,
 * so new values go at the end.
 */
public enum ActivityCategory {
    REELS("reels", Set.of()),
    POSTS("posts", Set.of()),
    LIKES("likes", Set.of("post", "reel")),
    COMMENTS("comments", Set.of()),
    SEARCHES("searches", Set.of("text", "hashtag")),
    /** The three manage tabs (docs/activity-manage/). Never reachable through {@code GET /{category}}: see {@link #of}. */
    MY_POSTS("manage.posts", Set.of("post", "reel", "story")),
    MY_COMMENTS("manage.comments", Set.of("comment", "reply")),
    MY_LIKES("manage.likes", Set.of("post", "reel", "comment"));

    private final String key;
    private final Set<String> types;

    ActivityCategory(String key, Set<String> types) {
        this.key = key;
        this.types = types;
    }

    /** True for the three manage tabs, which have their own endpoints. */
    public boolean isManage() { return this == MY_POSTS || this == MY_COMMENTS || this == MY_LIKES; }

    public String key() { return key; }

    /** The accepted values of the {@code type} filter; empty = the category takes no filter. */
    public Set<String> types() { return types; }

    /** {@code content_type} in {@code activity_views_by_user}, for the two view categories. */
    public String viewContentType() {
        return switch (this) {
            case REELS -> "reel";
            case POSTS -> "post";
            default -> throw new IllegalStateException("not a view category: " + key);
        };
    }

    public boolean isView() { return this == REELS || this == POSTS; }

    public static Optional<ActivityCategory> of(String raw) {
        if (raw == null) return Optional.empty();
        String k = raw.trim().toLowerCase(Locale.ROOT);
        for (ActivityCategory c : values()) if (!c.isManage() && c.key.equals(k)) return Optional.of(c);
        return Optional.empty();
    }
}
