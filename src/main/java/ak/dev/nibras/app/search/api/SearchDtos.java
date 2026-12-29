package ak.dev.nibras.app.search.api;

import ak.dev.nibras.app.post.dto.FeedItemResponse;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Wire shapes of the v2 search API (docs/search/TAG_SEARCH.md §API). Additive — the legacy {@code /api/v1/search} shape is untouched. */
public final class SearchDtos {

    private SearchDtos() { }

    public record Author(UUID id, String handle, String displayName, String avatarUrl, boolean verified) { }

    /** {@code ranges} are {@code [start, end)} pairs in UTF-16 code units of the returned {@code caption}. */
    public record Highlight(String field, List<int[]> ranges) { }

    public record Social(String label, int count) { }

    public record ContentItem(String contentType, UUID id, Author author, String caption, List<String> tags, String thumbnailUrl,
                              Integer durationSec, List<String> matchedOn, List<Highlight> highlights, Social social,
                              FeedItemResponse item, Map<String, Object> explain) { }

    public record TagRef(String key, String displayName, long postCount, String status) { }

    public record TagCard(String key, String displayName, long postCount, String status, boolean following, Map<String, String> description,
                          boolean trending) { }

    public record PersonItem(UUID id, String handle, String displayName, String avatarUrl, boolean verified, String matchedOn) { }

    /** type: TAG_CARD | CONTENT | PEOPLE | TAGS. */
    public record Section(String type, TagCard tag, List<ContentItem> items, List<PersonItem> people, List<TagRef> tags) {
        public static Section tagCard(TagCard t) { return new Section("TAG_CARD", t, null, null, null); }
        public static Section content(List<ContentItem> i) { return new Section("CONTENT", null, i, null, null); }
        public static Section people(List<PersonItem> p) { return new Section("PEOPLE", null, null, p, null); }
        public static Section tags(List<TagRef> t) { return new Section("TAGS", null, null, null, t); }
    }

    public record QueryInfo(String raw, String normalized, String language, String intent, String correctedFrom) { }

    /**
     * A support-resource card for sensitive queries. {@code key} / {@code messageKey} are always present; the owner's wording
     * ({@code title}, {@code body}, optional {@code linkUrl} / {@code linkLabel}) is added once an admin has written it, in the
     * query's language when available, else English, else any saved language ({@code language} says which). Null wording =
     * the client shows its generic line.
     */
    public record SupportCard(String key, String messageKey, String language, String title, String body, String linkUrl, String linkLabel) {
        public SupportCard(String key, String messageKey) { this(key, messageKey, null, null, null, null, null); }
    }

    public record Meta(long tookMs, int rankingVersion, String snapshotId, String queryId, boolean degraded, List<String> degradedStages,
                       int resultCount) { }

    public record SearchResponse(QueryInfo query, List<Section> sections, List<String> relatedSearches, List<TagRef> relatedTags,
                                 SupportCard supportCard, String nextCursor, Meta meta) { }

    // ── suggestions / trending / history ──

    /** type: TAG | PERSON | QUERY | RECENT. */
    public record Suggestion(String type, String text, String key, String subtitle, long count, String avatarUrl) { }

    public record SuggestResponse(String query, List<Suggestion> suggestions, long tookMs) { }

    public record TrendingItem(String type, String key, String displayName, long postCount, double velocity, boolean pinned) { }

    public record TrendingResponse(String region, String language, List<TrendingItem> tags, List<String> searches) { }

    public record HistoryItem(String query, java.time.Instant at) { }

    public record Settings(boolean historyEnabled, boolean personalizationEnabled, boolean hiddenFromSearch) { }

    // ── feedback ──

    /** event: IMPRESSION | CLICK | WATCH_COMPLETE | SAVE | SHARE | FOLLOW. */
    public record FeedbackEvent(String queryId, String contentType, UUID contentId, Integer position, String event, Integer dwellMs) { }

    public record FeedbackBatch(List<FeedbackEvent> events) { }
}
