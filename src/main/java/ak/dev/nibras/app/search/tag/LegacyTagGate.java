package ak.dev.nibras.app.search.tag;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.search.text.TextNormalizer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Makes the LEGACY tag surfaces (Cassandra topic tags under {@code /api/v1/tags/{tag}/content|usage|search|trending}, the post
 * hashtag feed under {@code /api/v1/hashtags/{tag}/*}, and the daily trending digest) honour the moderation state of the new tag
 * system (docs/search/TAG_SEARCH.md §4.5). Clients that fall back to the legacy pages — e.g. when the v2 tag page answers 404 —
 * must not be able to surface a banned or hidden tag that way.
 *
 * <table>
 *   <tr><th>State</th><th>Legacy tag page / feed</th><th>Usage count</th><th>Trending / autocomplete / digest</th></tr>
 *   <tr><td>ACTIVE, unknown</td><td>shown</td><td>shown</td><td>shown</td></tr>
 *   <tr><td>PENDING_REVIEW, RESTRICTED</td><td>shown (exact match)</td><td>shown</td><td>excluded (never promoted)</td></tr>
 *   <tr><td>HIDDEN</td><td>404 TAG_NOT_FOUND</td><td>404</td><td>excluded</td></tr>
 *   <tr><td>BANNED (incl. loose-key / alias spelling tricks)</td><td>404 TAG_NOT_FOUND</td><td>404</td><td>excluded</td></tr>
 * </table>
 *
 * <p>Answers are cached for 30 s per key (the same window as {@link TagService}'s banned snapshot; admin actions call
 * {@link #invalidate()}). If the tag database cannot be read, page requests answer 503 and promotion lists drop the tag:
 * a failure never exposes a tag that might be banned.</p>
 */
@Slf4j
@Component
public class LegacyTagGate {

    public static final String TAG_NOT_FOUND = "TAG_NOT_FOUND";
    private static final long TTL_MS = 30_000;
    private static final int MAX_ENTRIES = 10_000;

    private final TagService tags;
    private record Cached(TagService.Status status, long at) { }
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    public LegacyTagGate(TagService tags) {
        this.tags = tags;
        tags.onInvalidate(this::invalidate);
    }

    /** The moderation state of a raw legacy tag string; unknown or unparseable tags are ACTIVE. Throws when the DB is down. */
    public TagService.Status statusOf(String raw) {
        TextNormalizer.TagKeys k = TextNormalizer.tagKeys(raw);
        if (k == null) return TagService.Status.ACTIVE;
        long now = System.currentTimeMillis();
        Cached c = cache.get(k.canonical());
        if (c != null && now - c.at() < TTL_MS) return c.status();
        TagService.Status s = tags.statusOf(List.of(raw)).getOrDefault(k.canonical(), TagService.Status.ACTIVE);
        if (cache.size() >= MAX_ENTRIES) cache.clear();
        cache.put(k.canonical(), new Cached(s, now));
        return s;
    }

    /** Page / feed / count guard: 404 for HIDDEN and BANNED, 503 when the state cannot be read. */
    public void requireViewable(String raw) {
        TagService.Status s;
        try {
            s = statusOf(raw);
        } catch (RuntimeException e) {
            log.warn("[TAGS] legacy tag state unavailable, refusing the page: {}", e.getMessage());
            throw new AppException("Tags are temporarily unavailable.", HttpStatus.SERVICE_UNAVAILABLE, "TAGS_UNAVAILABLE");
        }
        if (s == TagService.Status.HIDDEN || s == TagService.Status.BANNED) {
            throw new AppException("Tag not found.", HttpStatus.NOT_FOUND, TAG_NOT_FOUND);
        }
    }

    /** True only for tags that may be promoted (trending, autocomplete, digests): ACTIVE or not in the tag system at all. */
    public boolean promotable(String raw) {
        try {
            return statusOf(raw) == TagService.Status.ACTIVE;
        } catch (RuntimeException e) {
            log.warn("[TAGS] legacy tag state unavailable, not promoting '{}' : {}", raw == null ? "" : raw.length() + " chars", e.getMessage());
            return false;
        }
    }

    /** Keeps only promotable items, preserving order. */
    public <T> List<T> filterPromotable(Collection<T> items, Function<T, String> tagOf) {
        return items.stream().filter(i -> promotable(tagOf.apply(i))).toList();
    }

    /** Admin tag actions call this so a ban / hide / unhide is honoured by the legacy pages immediately. */
    public void invalidate() { cache.clear(); }
}
