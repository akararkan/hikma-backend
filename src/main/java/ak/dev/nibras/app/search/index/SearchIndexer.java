package ak.dev.nibras.app.search.index;

import ak.dev.nibras.app.feed.store.ProfileLookup;
import ak.dev.nibras.app.moderation.workflow.PostPublicationGate;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.search.SearchProperties;
import ak.dev.nibras.app.search.enrich.EnrichmentStore;
import ak.dev.nibras.app.search.rank.SpamScorer;
import ak.dev.nibras.app.search.tag.TagService;
import ak.dev.nibras.app.search.text.LanguageIdentifier;
import ak.dev.nibras.app.search.text.TagExtractor;
import ak.dev.nibras.app.search.text.TextNormalizer;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

/**
 * Builds the search document of one item from its AUTHORITATIVE state and writes (or removes) it. This is the first half of
 * the double gate (spec rule 1): the index is fed only from items that are approved and visible. The second half is the
 * query-time {@code VisibilityGate}.
 *
 * <p>The indexer reads the source of truth each time instead of trusting event payloads, which makes every event
 * idempotent and lets a stale or duplicated message do no harm.</p>
 */
@Slf4j
@Service
public class SearchIndexer {

    public enum Outcome { INDEXED, REMOVED, SKIPPED }

    private static final Set<String> DEAD = Set.of("DELETED", "REMOVED", "REJECTED");

    private final PostByIdRepository posts;
    private final TagService tags;
    private final SearchEngine engine;
    private final ProfileLookup profiles;
    private final NamedParameterJdbcTemplate jdbc;
    private final SearchProperties props;
    private final EnrichmentStore enrichment;
    private final ObjectProvider<PostPublicationGate> gate;
    private final MeterRegistry meters;

    public SearchIndexer(PostByIdRepository posts, TagService tags, SearchEngine engine, ProfileLookup profiles,
                         NamedParameterJdbcTemplate jdbc, SearchProperties props, EnrichmentStore enrichment,
                         ObjectProvider<PostPublicationGate> gate, MeterRegistry meters) {
        this.posts = posts; this.tags = tags; this.engine = engine; this.profiles = profiles; this.jdbc = jdbc;
        this.props = props; this.enrichment = enrichment; this.gate = gate; this.meters = meters;
    }

    /** Index or de-index one post. {@code bump} forces the version past any existing document (admin repair / reindex). */
    public Outcome indexPost(UUID postId, boolean bump) {
        if (!props.isEnabled()) return Outcome.SKIPPED;
        PostByIdEntity p = posts.findById(postId).orElse(null);
        if (p == null) { remove("POST", postId, true); remove("REEL", postId, true); return Outcome.REMOVED; }
        String contentType = contentTypeOf(p);
        String other = "REEL".equals(contentType) ? "POST" : "REEL";
        if (contentType == null) { remove("POST", postId, true); remove("REEL", postId, true); return Outcome.SKIPPED; }

        String why = notIndexableReason(p);
        if (why != null) {
            // a status flip POST↔REEL cannot happen, but a stray row of the other type must not linger
            engine.delete(other, postId);
            engine.delete(contentType, postId);
            if (DEAD.contains(String.valueOf(p.getStatus()).toUpperCase(Locale.ROOT))) tags.untag(contentType, postId);
            meters.counter("search.index", "outcome", "removed", "why", why).increment();
            return Outcome.REMOVED;
        }

        String text = p.getTextContent() == null ? "" : p.getTextContent();
        List<TagService.Assigned> assigned = tags.assign(contentType, postId, text, p.getAuthorId());
        String caption = TagExtractor.withoutTags(text);

        // enrichment layers (OCR / ASR) that passed their quality gate
        Map<String, EnrichmentStore.Layer> layers = enrichment.layersOf(contentType, postId);
        String ocr = layerText(layers, "OCR"), asr = layerText(layers, "ASR");
        String place = p.getLocationName() == null ? "" : p.getLocationName();
        String alt = "";

        // tags text: the first ten slots (the rest are stored and browsable but ignored for ranking) plus their approved aliases
        List<String> tagWords = new ArrayList<>();
        List<SpamScorer.TagIn> tagIn = new ArrayList<>();
        for (TagService.Assigned a : assigned) {
            tagIn.add(new SpamScorer.TagIn(a.key(), TextNormalizer.looseOfStrict(a.key()).replace("_", ""), a.position()));
            if (a.position() <= TagExtractor.HALF_WEIGHT_SLOTS) {
                tagWords.add(a.key().replace('_', ' '));
                for (String alias : aliasesOf(a.tagId())) tagWords.add(alias.replace('_', ' '));
            }
        }
        String tagsText = String.join(" ", tagWords);

        LanguageIdentifier.Detection lang = LanguageIdentifier.detect(caption + " " + tagsText);
        enrichment.markDone(contentType, postId, "LANGUAGE", lang.language(), lang.confidence());

        int copied = count("SELECT count(DISTINCT author_id) FROM search_documents WHERE dup_key = :k AND author_id <> :a AND content_id <> :id", p, caption);
        int same = count("SELECT count(*) FROM search_documents WHERE dup_key = :k AND author_id = :a AND content_id <> :id", p, caption);
        boolean hasMedia = p.getMediaUrls() != null && !p.getMediaUrls().isEmpty();
        SpamScorer.Result spam = SpamScorer.score(new SpamScorer.Input(caption, tagIn, ocr, asr, alt, place, copied, same, lang.confidence(), hasMedia));

        String tagsS = TextNormalizer.strict(tagsText), captionS = TextNormalizer.strict(caption);
        String ocrAsr = (ocr + " " + asr).trim(), altPlace = (alt + " " + place).trim();
        long version = Math.max(epoch(p.getUpdatedAt()), Math.max(epoch(p.getCreatedAt()), enrichment.maxUpdated(contentType, postId)));
        if (bump) version = Math.max(version, System.currentTimeMillis());

        Map<String, String> state = new LinkedHashMap<>();
        for (Map.Entry<String, EnrichmentStore.Layer> e : layers.entrySet()) state.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue().state());
        state.putIfAbsent("language", "DONE");

        SearchEngine.IndexDocument doc = new SearchEngine.IndexDocument(contentType, postId, p.getAuthorId(), version, postKind(p),
                "und".equals(lang.language()) ? null : lang.language(), lang.confidence(), caption, tagsText, ocr, asr, alt, place,
                tagsS, TextNormalizer.loose(tagsText), captionS, TextNormalizer.looseStem(caption, lang.language()),
                TextNormalizer.strict(ocrAsr), TextNormalizer.looseStem(ocrAsr, lang.language()), TextNormalizer.strict(altPlace), TextNormalizer.looseStem(altPlace, lang.language()),
                p.getVisibility() == null ? "PUBLIC" : p.getVisibility(), p.getCreatedAt() == null ? Instant.now() : p.getCreatedAt(),
                thumbnailOf(p), null, spam.quality(), spam.spam(), reasonsWithUnfit(spam), spam.dupKey(), state);
        engine.upsert(doc);
        meters.counter("search.index", "outcome", "indexed").increment();
        return Outcome.INDEXED;
    }

    /** Reason codes, plus {@code ;unfit=key|key} — the tags the ranker must ignore for this item. */
    static String reasonsWithUnfit(SpamScorer.Result r) {
        String reasons = String.join(",", r.reasons());
        return r.unfitTagKeys().isEmpty() ? reasons : reasons + ";unfit=" + String.join("|", r.unfitTagKeys());
    }

    /** The reason a post must NOT be in the index, or null when it may be. */
    public String notIndexableReason(PostByIdEntity p) {
        String status = p.getStatus();
        if (status != null && !"PUBLISHED".equalsIgnoreCase(status)) return "STATUS_" + status.toUpperCase(Locale.ROOT);
        if (Boolean.TRUE.equals(p.getLimited())) return "LIMITED";      // text moderation v2: a limited caption is never searchable
        String vis = p.getVisibility() == null ? "PUBLIC" : p.getVisibility().toUpperCase(Locale.ROOT);
        boolean publicVis = "PUBLIC".equals(vis);
        boolean followers = "FOLLOWERS_ONLY".equals(vis) || "FOLLOWERS".equals(vis);
        if (!publicVis && !(followers && props.getIndex().isIndexFollowersOnly())) return "VISIBILITY_" + vis;
        if (p.getAuthorId() == null) return "NO_AUTHOR";
        ProfileLookup.Profile author = profiles.one(p.getAuthorId());
        if (author != null && !author.active()) return "AUTHOR_INACTIVE";
        Boolean hidden = jdbc.query("SELECT hidden_from_search FROM user_search_settings WHERE user_id = :u", Map.of("u", p.getAuthorId()),
                rs -> rs.next() ? rs.getBoolean(1) : Boolean.FALSE);
        if (Boolean.TRUE.equals(hidden)) return "AUTHOR_OPTED_OUT";
        PostPublicationGate g = gate.getIfAvailable();
        if (g != null && g.hasWaits(p.getId())) return "MEDIA_PENDING_APPROVAL";
        if (p.getTextContent() == null || p.getTextContent().isBlank()) {
            boolean hasMedia = p.getMediaUrls() != null && !p.getMediaUrls().isEmpty();
            if (!hasMedia) return "EMPTY";
        }
        return null;
    }

    private void remove(String type, UUID id, boolean untag) {
        engine.delete(type, id);
        if (untag) tags.untag(type, id);
    }

    /** REEL or POST (null = not a searchable content type here: stories, bare reposts). */
    public String contentTypeOf(PostByIdEntity p) {
        String t = p.getPostType() == null ? "" : p.getPostType().toUpperCase(Locale.ROOT);
        if ("STORY".equals(t)) return null;
        if ("REPOST".equals(t) && (p.getTextContent() == null || p.getTextContent().isBlank())) return null;
        String ct = "REEL".equals(t) ? "REEL" : "POST";
        return props.getIndex().getContentTypes().contains(ct) ? ct : null;
    }

    static String postKind(PostByIdEntity p) {
        String t = p.getPostType() == null ? "" : p.getPostType().toUpperCase(Locale.ROOT);
        if ("REEL".equals(t)) return "REEL";
        if ("VOICE_POST".equals(t)) return "VOICE";
        List<String> types = p.getMediaTypes();
        if (types != null) {
            boolean image = false, video = false;
            for (String m : types) {
                if ("VIDEO".equalsIgnoreCase(m)) video = true;
                if ("IMAGE".equalsIgnoreCase(m)) image = true;
            }
            if (video) return "VIDEO";
            if (image) return "PHOTO";
        }
        return "TEXT";
    }

    private static String thumbnailOf(PostByIdEntity p) {
        if (p.getThumbnailUrl() != null && !p.getThumbnailUrl().isBlank()) return p.getThumbnailUrl();
        if (p.getMediaUrls() == null || p.getMediaUrls().isEmpty()) return null;
        List<String> types = p.getMediaTypes();
        for (int i = 0; i < p.getMediaUrls().size(); i++) {
            if (types != null && i < types.size() && "IMAGE".equalsIgnoreCase(types.get(i))) return p.getMediaUrls().get(i);
        }
        return null;
    }

    private List<String> aliasesOf(long tagId) {
        return jdbc.queryForList("SELECT alias_key FROM tag_aliases WHERE tag_id = :t AND approved = true LIMIT 5", Map.of("t", tagId), String.class);
    }

    private int count(String sql, PostByIdEntity p, String caption) {
        String key = SpamScorer.dupKey(TextNormalizer.strictTokens(caption));
        if (key == null) return 0;
        Integer n = jdbc.queryForObject(sql, Map.of("k", key, "a", p.getAuthorId(), "id", p.getId()), Integer.class);
        return n == null ? 0 : n;
    }

    private static String layerText(Map<String, EnrichmentStore.Layer> layers, String name) {
        EnrichmentStore.Layer l = layers.get(name);
        return l != null && "DONE".equals(l.state()) && l.body() != null ? l.body() : "";
    }

    private static long epoch(Instant i) { return i == null ? 0 : i.toEpochMilli(); }
}
