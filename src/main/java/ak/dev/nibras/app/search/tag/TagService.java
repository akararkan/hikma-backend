package ak.dev.nibras.app.search.tag;

import ak.dev.nibras.app.search.SearchProperties;
import ak.dev.nibras.app.search.text.LanguageIdentifier;
import ak.dev.nibras.app.search.text.TagExtractor;
import ak.dev.nibras.app.search.text.TextNormalizer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tags as first-class topics (spec §4): resolution (canonical → approved alias → merged primary), creation, assignment to
 * content, lifecycle states, language-aware banned matching, composer suggestions, counts and related tags.
 *
 * <p>Counts and related tags are computed over {@code search_documents}, which only ever holds APPROVED, visible items — so a
 * pending, held, rejected or deleted post can never raise a tag's total (rule 1).</p>
 */
@Slf4j
@Service
public class TagService {

    public enum Status { ACTIVE, PENDING_REVIEW, RESTRICTED, HIDDEN, BANNED }

    public record TagRow(long id, String canonicalKey, String looseKey, String displayName, String kind, String language,
                         String script, Status status, Long mergedInto, Integer topicId) {
        /** Suggested, trending, related and promoted anywhere? Only ACTIVE tags are. */
        public boolean promotable() { return status == Status.ACTIVE; }
        /** Searchable by exact match? ACTIVE, PENDING_REVIEW and RESTRICTED are; HIDDEN and BANNED are not. */
        public boolean searchable() { return status == Status.ACTIVE || status == Status.PENDING_REVIEW || status == Status.RESTRICTED; }
    }

    public record Assigned(long tagId, String key, String display, Status status, int position, String source) { }

    private static final RowMapper<TagRow> TAG = (rs, i) -> new TagRow(rs.getLong("id"), rs.getString("canonical_key"),
            rs.getString("loose_key"), rs.getString("display_name"), rs.getString("kind"), rs.getString("language"),
            rs.getString("script"), Status.valueOf(rs.getString("status")),
            (Long) rs.getObject("merged_into"), (Integer) rs.getObject("topic_id"));

    private static final String COLS = "id, canonical_key, loose_key, display_name, kind, language, script, status, merged_into, topic_id";

    private final NamedParameterJdbcTemplate jdbc;
    private final SearchProperties props;
    private final org.springframework.context.ApplicationEventPublisher events;

    private record BannedSnapshot(Set<String> keys, long loadedAt) { }
    /** Text moderation v2 (optional): drops a tag that is on the word list. Absent or mode off = nothing changes. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.moderation.text.service.TextModerationService textMod;
    private final AtomicReference<BannedSnapshot> banned = new AtomicReference<>(new BannedSnapshot(Set.of(), 0));

    public TagService(NamedParameterJdbcTemplate jdbc, SearchProperties props,
                      org.springframework.context.ApplicationEventPublisher events) {
        this.jdbc = jdbc; this.props = props; this.events = events;
    }

    // ── lookup ──────────────────────────────────────────────────────────────────

    public Optional<TagRow> byId(long id) {
        return jdbc.query("SELECT " + COLS + " FROM tags WHERE id = :id", Map.of("id", id), TAG).stream().findFirst();
    }

    public Optional<TagRow> byCanonical(String canonical) {
        return jdbc.query("SELECT " + COLS + " FROM tags WHERE canonical_key = :k", Map.of("k", canonical), TAG).stream().findFirst();
    }

    /** Follow {@code merged_into} to the primary tag (bounded, loop-safe). */
    public TagRow primary(TagRow t) {
        TagRow cur = t;
        for (int hop = 0; hop < 5 && cur.mergedInto() != null; hop++) {
            Optional<TagRow> next = byId(cur.mergedInto());
            if (next.isEmpty()) break;
            cur = next.get();
        }
        return cur;
    }

    /** canonical key → approved alias → primary tag. Empty when no such tag exists. */
    public Optional<TagRow> resolve(TextNormalizer.TagKeys k) {
        if (k == null) return Optional.empty();
        Optional<TagRow> direct = byCanonical(k.canonical());
        if (direct.isPresent()) return Optional.of(primary(direct.get()));
        List<TagRow> viaAlias = jdbc.query("SELECT t." + COLS.replace(", ", ", t.") + " FROM tag_aliases a JOIN tags t ON t.id = a.tag_id "
                + "WHERE a.approved = true AND a.alias_key IN (:c, :l)", new MapSqlParameterSource("c", k.canonical()).addValue("l", k.loose()), TAG);
        return viaAlias.isEmpty() ? Optional.empty() : Optional.of(primary(viaAlias.get(0)));
    }

    /** Resolve a user-supplied tag key (path segment) the way the tag page needs it. */
    public Optional<TagRow> resolveKey(String raw) {
        return resolve(TextNormalizer.tagKeys(raw));
    }

    // ── banned / restricted matching (language-aware) ───────────────────────────

    /**
     * True when the key — or its loose form, or any alias of a BANNED tag — matches a banned tag. Matching on loose keys is
     * what stops spelling tricks (Arabic-keyboard variants, ZWNJ, diacritics) from defeating a ban.
     */
    public boolean isBanned(TextNormalizer.TagKeys k) {
        if (k == null) return false;
        Set<String> keys = bannedKeys();
        return keys.contains(k.canonical()) || keys.contains(k.loose());
    }

    private Set<String> bannedKeys() {
        BannedSnapshot s = banned.get();
        if (System.currentTimeMillis() - s.loadedAt() < 30_000) return s.keys();
        Set<String> out = new HashSet<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT canonical_key, loose_key FROM tags WHERE status = 'BANNED'", Map.of())) {
            out.add((String) r.get("canonical_key")); out.add((String) r.get("loose_key"));
        }
        for (Map<String, Object> r : jdbc.queryForList("SELECT a.alias_key FROM tag_aliases a JOIN tags t ON t.id = a.tag_id WHERE t.status = 'BANNED'", Map.of())) {
            String a = (String) r.get("alias_key");
            out.add(a);
            out.add(TextNormalizer.looseOfStrict(a).replace("_", ""));
        }
        banned.set(new BannedSnapshot(Set.copyOf(out), System.currentTimeMillis()));
        return banned.get().keys();
    }

    /** Admin changes call this so a ban or unban takes effect immediately instead of after the 30 s cache. */
    public void invalidateBanned() {
        banned.set(new BannedSnapshot(Set.of(), 0));
        for (Runnable r : invalidationListeners) {
            try { r.run(); } catch (RuntimeException ignored) { /* a listener must never break an admin action */ }
        }
    }

    private final List<Runnable> invalidationListeners = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** Caches derived from tag states (e.g. {@link LegacyTagGate}) register here to be cleared on every ban / hide / unban. */
    public void onInvalidate(Runnable listener) { if (listener != null) invalidationListeners.add(listener); }

    // ── assignment to content ───────────────────────────────────────────────────

    /**
     * Extracts the caption's tags, resolves or creates each, and REPLACES the item's tag set (so an edit that turns
     * {@code #foo} into {@code #bar} leaves nothing behind). BANNED tags are dropped (policy {@code DROP}) and reported.
     */
    @Transactional
    public List<Assigned> assign(String contentType, UUID contentId, String caption) {
        return assign(contentType, contentId, caption, null);
    }

    /** Text moderation v2: {@code authorId} (may be null) lets the tag surface's mode and rollout apply; a tag that is on the word list is dropped. */
    @Transactional
    public List<Assigned> assign(String contentType, UUID contentId, String caption, UUID authorId) {
        List<TagExtractor.ExtractedTag> extracted = TagExtractor.extract(caption, props.getTags().getMaxPerItem());
        jdbc.update("DELETE FROM content_tags WHERE content_type = :t AND content_id = :id", Map.of("t", contentType, "id", contentId));
        List<Assigned> out = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        int position = 0;
        for (TagExtractor.ExtractedTag e : extracted) {
            TextNormalizer.TagKeys k = new TextNormalizer.TagKeys(e.canonical(), e.loose(), e.display());
            if (isBanned(k)) { log.debug("[TAGS] banned tag dropped from {} {}", contentType, contentId); continue; }
            if (textMod != null && !textMod.tagAllowed(authorId, "TAG_ASSIGN:" + contentType, contentId.toString(), e.display())) { continue; }
            TagRow t = resolveOrCreate(k);
            if (t.status() == Status.BANNED || !seen.add(t.id())) continue;
            position++;
            jdbc.update("INSERT INTO content_tags (content_type, content_id, tag_id, position, source) VALUES (:t, :c, :tag, :p, 'AUTHOR') "
                    + "ON CONFLICT DO NOTHING", new MapSqlParameterSource("t", contentType).addValue("c", contentId)
                    .addValue("tag", t.id()).addValue("p", position));
            out.add(new Assigned(t.id(), t.canonicalKey(), t.displayName(), t.status(), position, "AUTHOR"));
        }
        return out;
    }

    @Transactional
    public void untag(String contentType, UUID contentId) {
        jdbc.update("DELETE FROM content_tags WHERE content_type = :t AND content_id = :id", Map.of("t", contentType, "id", contentId));
    }

    /** The tags currently attached to one item, in author order. */
    public List<Assigned> tagsOf(String contentType, UUID contentId) {
        return jdbc.query("SELECT t.id, t.canonical_key, t.display_name, t.status, ct.position, ct.source FROM content_tags ct "
                        + "JOIN tags t ON t.id = ct.tag_id WHERE ct.content_type = :t AND ct.content_id = :id ORDER BY ct.position",
                Map.of("t", contentType, "id", contentId),
                (rs, i) -> new Assigned(rs.getLong(1), rs.getString(2), rs.getString(3), Status.valueOf(rs.getString(4)), rs.getInt(5), rs.getString(6)));
    }

    TagRow resolveOrCreate(TextNormalizer.TagKeys k) {
        Optional<TagRow> existing = resolve(k);
        if (existing.isPresent()) return existing.get();

        // joined-form rule: "my_tag" when "mytag" already exists is the same tag — auto-alias (approved), no review needed
        String joined = TextNormalizer.joined(k.canonical());
        if (!joined.equals(k.canonical())) {
            Optional<TagRow> j = byCanonical(joined);
            if (j.isPresent()) {
                TagRow primary = primary(j.get());
                addAlias(k.canonical(), primary.id(), "JOINED_FORM", true, "SYSTEM");
                return primary;
            }
        }
        LanguageIdentifier.Detection d = LanguageIdentifier.detect(k.display().replace('_', ' '));
        long id = jdbc.queryForObject("INSERT INTO tags (canonical_key, loose_key, display_name, kind, language, script, status) "
                        + "VALUES (:c, :l, :d, 'USER', :lang, :script, 'ACTIVE') ON CONFLICT (canonical_key) DO UPDATE SET updated_at = tags.updated_at "
                        + "RETURNING id",
                new MapSqlParameterSource("c", k.canonical()).addValue("l", k.loose()).addValue("d", k.display())
                        .addValue("lang", "und".equals(d.language()) ? null : d.language()).addValue("script", d.script()), Long.class);
        // the reverse case ("mytag" created while "my_tag" exists) is a proposal for the review queue — never merged on similarity alone
        for (Map<String, Object> r : jdbc.queryForList("SELECT id FROM tags WHERE replace(canonical_key, '_', '') = :j AND canonical_key <> :c AND merged_into IS NULL LIMIT 1",
                Map.of("j", k.canonical(), "c", k.canonical()))) {
            addAlias(k.canonical(), ((Number) r.get("id")).longValue(), "JOINED_FORM", false, "SYSTEM");
        }
        return byId(id).orElseThrow();
    }

    void addAlias(String aliasKey, long tagId, String kind, boolean approved, String by) {
        jdbc.update("INSERT INTO tag_aliases (alias_key, tag_id, alias_kind, approved, proposed_by) VALUES (:a, :t, :k, :ap, :by) "
                        + "ON CONFLICT (alias_key) DO NOTHING",
                new MapSqlParameterSource("a", aliasKey).addValue("t", tagId).addValue("k", kind).addValue("ap", approved).addValue("by", by));
    }

    // ── counts, pages, suggestions ──────────────────────────────────────────────

    /** Approved, visible items using the tag — never anything held, rejected or deleted. */
    public long postCount(long tagId) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM content_tags ct JOIN search_documents sd ON sd.content_type = ct.content_type "
                + "AND sd.content_id = ct.content_id WHERE ct.tag_id = :t AND" + ak.dev.nibras.app.user.privacy.PrivateAccountSql.SD_AUTHOR_NOT_PRIVATE, Map.of("t", tagId), Long.class);
        return n == null ? 0 : n;
    }

    public Map<Long, Long> postCounts(Collection<Long> tagIds) {
        if (tagIds.isEmpty()) return Map.of();
        Map<Long, Long> out = new HashMap<>();
        jdbc.query("SELECT ct.tag_id, count(*) FROM content_tags ct JOIN search_documents sd ON sd.content_type = ct.content_type "
                        + "AND sd.content_id = ct.content_id WHERE ct.tag_id IN (:ids) AND" + ak.dev.nibras.app.user.privacy.PrivateAccountSql.SD_AUTHOR_NOT_PRIVATE + "GROUP BY ct.tag_id",
                Map.of("ids", tagIds), rs -> { out.put(rs.getLong(1), rs.getLong(2)); });
        return out;
    }

    public record Suggestion(TagRow tag, long postCount) { }

    /** Composer suggestions: ACTIVE tags by prefix (strict then loose) and trigram similarity, with post counts. */
    public List<Suggestion> suggest(String prefix, int limit) {
        TextNormalizer.TagKeys k = TextNormalizer.tagKeys(prefix == null ? "" : prefix.replaceFirst("^#", ""));
        String strict = k != null ? k.canonical() : TextNormalizer.strict(prefix == null ? "" : prefix).replace(' ', '_');
        String loose = k != null ? k.loose() : TextNormalizer.loose(prefix == null ? "" : prefix).replace(" ", "");
        if (strict.isEmpty()) return List.of();
        List<TagRow> rows = jdbc.query("SELECT " + COLS + ", (CASE WHEN canonical_key LIKE :sp THEN 2 WHEN loose_key LIKE :lp THEN 1 ELSE 0 END) AS m, "
                        + "similarity(canonical_key, :s) AS sim FROM tags WHERE status = 'ACTIVE' AND merged_into IS NULL AND "
                        + "(canonical_key LIKE :sp OR loose_key LIKE :lp OR (length(:s) >= 3 AND canonical_key % :s)) "
                        + "ORDER BY m DESC, sim DESC LIMIT :lim",
                new MapSqlParameterSource("sp", like(strict) + "%").addValue("lp", like(loose) + "%").addValue("s", strict)
                        .addValue("lim", Math.max(1, Math.min(limit, 25)) * 3), TAG);
        Map<Long, Long> counts = postCounts(rows.stream().map(TagRow::id).toList());
        return rows.stream().map(t -> new Suggestion(t, counts.getOrDefault(t.id(), 0L)))
                .sorted(Comparator.comparingLong(Suggestion::postCount).reversed()).limit(Math.max(1, Math.min(limit, 25))).toList();
    }

    public record Related(TagRow tag, long cooccurrence, double pmi) { }

    /** Co-occurring ACTIVE tags by pointwise mutual information with a minimum support (never raw counts). */
    public List<Related> related(long tagId, int limit) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM search_documents", Map.of(), Long.class);
        long total = n == null ? 0 : n;
        long dfA = postCount(tagId);
        if (total == 0 || dfA == 0) return List.of();
        String sql = "WITH base AS (SELECT ct.content_type, ct.content_id FROM content_tags ct JOIN search_documents sd ON sd.content_type = ct.content_type "
                + "AND sd.content_id = ct.content_id WHERE ct.tag_id = :t), "
                + "co AS (SELECT ct2.tag_id, count(*) AS c FROM content_tags ct2 JOIN base b ON b.content_type = ct2.content_type AND b.content_id = ct2.content_id "
                + "WHERE ct2.tag_id <> :t GROUP BY ct2.tag_id HAVING count(*) >= :minSupport), "
                + "df AS (SELECT ct3.tag_id, count(*) AS d FROM content_tags ct3 JOIN search_documents sd3 ON sd3.content_type = ct3.content_type "
                + "AND sd3.content_id = ct3.content_id WHERE ct3.tag_id IN (SELECT tag_id FROM co) GROUP BY ct3.tag_id) "
                + "SELECT t.id, t.canonical_key, t.loose_key, t.display_name, t.kind, t.language, t.script, t.status, t.merged_into, t.topic_id, "
                + "co.c, ln((co.c::float8 * :n) / (:dfa::float8 * df.d)) AS pmi FROM co JOIN df ON df.tag_id = co.tag_id JOIN tags t ON t.id = co.tag_id "
                + "WHERE t.status = 'ACTIVE' AND t.merged_into IS NULL ORDER BY pmi DESC, co.c DESC LIMIT :lim";
        return jdbc.query(sql, new MapSqlParameterSource("t", tagId).addValue("minSupport", props.getTags().getRelatedMinSupport())
                        .addValue("n", total).addValue("dfa", dfA).addValue("lim", limit),
                (rs, i) -> new Related(TAG.mapRow(rs, i), rs.getLong("c"), rs.getDouble("pmi")));
    }

    private static String like(String s) { return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_"); }

    // ── follow (feeds the personalized-feed interest profile) ───────────────────

    @Transactional
    public boolean follow(UUID userId, long tagId) {
        if (!props.getTags().isFollowEnabled()) return false;
        int n = jdbc.update("INSERT INTO tag_follows (user_id, tag_id) VALUES (:u, :t) ON CONFLICT DO NOTHING", Map.of("u", userId, "t", tagId));
        return n > 0;
    }

    @Transactional
    public boolean unfollow(UUID userId, long tagId) {
        return jdbc.update("DELETE FROM tag_follows WHERE user_id = :u AND tag_id = :t", Map.of("u", userId, "t", tagId)) > 0;
    }

    public boolean follows(UUID userId, long tagId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM tag_follows WHERE user_id = :u AND tag_id = :t", Map.of("u", userId, "t", tagId), Integer.class);
        return n != null && n > 0;
    }

    public Set<Long> followedTagIds(UUID userId) {
        return new HashSet<>(jdbc.queryForList("SELECT tag_id FROM tag_follows WHERE user_id = :u", Map.of("u", userId), Long.class));
    }

    /** Tags the item carries, for a state warning in the composer (restricted / banned). */
    public Map<String, Status> statusOf(Collection<String> displayOrKeys) {
        Map<String, Status> out = new LinkedHashMap<>();
        for (String raw : displayOrKeys) {
            TextNormalizer.TagKeys k = TextNormalizer.tagKeys(raw);
            if (k == null) continue;
            if (isBanned(k)) { out.put(k.canonical(), Status.BANNED); continue; }
            resolve(k).ifPresentOrElse(t -> out.put(k.canonical(), t.status()), () -> out.put(k.canonical(), Status.ACTIVE));
        }
        return out;
    }
}
