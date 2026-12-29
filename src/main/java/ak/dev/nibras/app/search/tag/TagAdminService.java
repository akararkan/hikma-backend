package ak.dev.nibras.app.search.tag;

import ak.dev.nibras.app.search.index.SearchSync;
import ak.dev.nibras.app.search.text.TextNormalizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/** Admin tag operations (spec §4.4, §4.5): every one is audited in {@code tag_admin_audit}; merges and bans re-index what they touch. */
@Slf4j
@Service
public class TagAdminService {

    private final NamedParameterJdbcTemplate jdbc;
    private final TagService tags;
    private final SearchSync sync;
    private final ObjectMapper mapper;

    public TagAdminService(NamedParameterJdbcTemplate jdbc, TagService tags, SearchSync sync, ObjectMapper mapper) {
        this.jdbc = jdbc; this.tags = tags; this.sync = sync; this.mapper = mapper;
    }

    public List<Map<String, Object>> list(String status, String q, int page, int size) {
        String key = q == null || q.isBlank() ? null : TextNormalizer.strict(q).replace(' ', '_');
        MapSqlParameterSource p = new MapSqlParameterSource("s", status).addValue("q", key == null ? null : key.replace("_", "\\_") + "%")
                .addValue("n", Math.min(size, 100)).addValue("o", Math.max(0, page) * Math.min(size, 100));
        return jdbc.queryForList("SELECT t.id, t.canonical_key, t.loose_key, t.display_name, t.kind, t.language, t.status, t.merged_into, t.created_at, "
                + "(SELECT count(*) FROM content_tags ct JOIN search_documents sd ON sd.content_type = ct.content_type AND sd.content_id = ct.content_id WHERE ct.tag_id = t.id) AS post_count "
                + "FROM tags t WHERE (:s::text IS NULL OR t.status = :s) AND (:q::text IS NULL OR t.canonical_key LIKE :q OR t.loose_key LIKE :q) "
                + "ORDER BY post_count DESC, t.created_at DESC LIMIT :n OFFSET :o", p);
    }

    @Transactional
    public void setStatus(long tagId, String status, UUID admin, String reason) {
        TagService.Status st = TagService.Status.valueOf(status);
        TagService.TagRow t = tags.byId(tagId).orElseThrow(() -> new NoSuchElementException("tag"));
        List<UUID> affected = List.of();
        if (st == TagService.Status.BANNED && props_dropBanned()) {
            affected = jdbc.queryForList("SELECT content_id FROM content_tags WHERE tag_id = :t LIMIT 5000", Map.of("t", tagId), UUID.class);
            jdbc.update("DELETE FROM content_tags WHERE tag_id = :t", Map.of("t", tagId));
            jdbc.update("DELETE FROM tag_follows WHERE tag_id = :t", Map.of("t", tagId));
            jdbc.update("DELETE FROM trending_tags WHERE tag_id = :t", Map.of("t", tagId));
        }
        jdbc.update("UPDATE tags SET status = :s, updated_at = now() WHERE id = :t", Map.of("s", st.name(), "t", tagId));
        tags.invalidateBanned();
        audit(tagId, admin, st.name(), Map.of("from", t.status().name(), "reason", nz(reason)));
        affected.forEach(id -> sync.contentChanged(id, "TAG_BANNED"));
    }

    private boolean props_dropBanned() { return true; }

    /** Re-points content, follows and aliases from {@code from} to {@code into}; the old keys stay as approved aliases. Affected items are re-indexed. */
    @Transactional
    public int merge(long fromId, long intoId, UUID admin, String reason) {
        if (fromId == intoId) throw new IllegalArgumentException("cannot merge a tag into itself");
        TagService.TagRow from = tags.byId(fromId).orElseThrow(() -> new NoSuchElementException("from"));
        TagService.TagRow into = tags.primary(tags.byId(intoId).orElseThrow(() -> new NoSuchElementException("into")));
        if (into.id() == fromId) throw new IllegalArgumentException("merge would create a loop");
        List<UUID> affected = jdbc.queryForList("SELECT content_id FROM content_tags WHERE tag_id = :f", Map.of("f", fromId), UUID.class);
        jdbc.update("UPDATE content_tags ct SET tag_id = :i WHERE ct.tag_id = :f AND NOT EXISTS (SELECT 1 FROM content_tags x WHERE x.content_type = ct.content_type AND x.content_id = ct.content_id AND x.tag_id = :i)",
                Map.of("i", into.id(), "f", fromId));
        jdbc.update("DELETE FROM content_tags WHERE tag_id = :f", Map.of("f", fromId));
        jdbc.update("INSERT INTO tag_follows (user_id, tag_id, created_at) SELECT user_id, :i, created_at FROM tag_follows WHERE tag_id = :f ON CONFLICT DO NOTHING", Map.of("i", into.id(), "f", fromId));
        jdbc.update("DELETE FROM tag_follows WHERE tag_id = :f", Map.of("f", fromId));
        jdbc.update("UPDATE tag_aliases SET tag_id = :i WHERE tag_id = :f", Map.of("i", into.id(), "f", fromId));
        jdbc.update("DELETE FROM trending_tags WHERE tag_id = :f", Map.of("f", fromId));
        tags.addAlias(from.canonicalKey(), into.id(), "SYNONYM", true, "ADMIN");
        if (!from.looseKey().equals(from.canonicalKey())) tags.addAlias(from.looseKey(), into.id(), "MISSPELLING", true, "ADMIN");
        jdbc.update("UPDATE tags SET merged_into = :i, updated_at = now() WHERE id = :f", Map.of("i", into.id(), "f", fromId));
        tags.invalidateBanned();
        audit(fromId, admin, "MERGE", Map.of("into", into.id(), "reason", nz(reason), "items", affected.size()));
        affected.forEach(id -> sync.contentChanged(id, "TAG_MERGED"));
        return affected.size();
    }

    // ── aliases: suggested by the system or proposed by admins; only approved ones are applied ──

    public List<Map<String, Object>> aliases(boolean pendingOnly, int limit) {
        return jdbc.queryForList("SELECT a.alias_key, a.alias_kind, a.approved, a.proposed_by, a.created_at, t.id AS tag_id, t.display_name FROM tag_aliases a JOIN tags t ON t.id = a.tag_id "
                + "WHERE (:p = false OR a.approved = false) ORDER BY a.created_at DESC LIMIT :n", Map.of("p", pendingOnly, "n", Math.min(limit, 200)));
    }

    public void propose(long tagId, String alias, String kind, UUID admin, boolean approve) {
        TextNormalizer.TagKeys k = TextNormalizer.tagKeys(alias);
        if (k == null) throw new IllegalArgumentException("invalid alias");
        if (!Set.of("SYNONYM", "TRANSLATION", "TRANSLITERATION", "MISSPELLING", "JOINED_FORM").contains(kind)) throw new IllegalArgumentException("invalid kind");
        if (tags.byCanonical(k.canonical()).filter(t -> t.id() != tagId && t.mergedInto() == null).isPresent())
            throw new IllegalArgumentException("that key is already a tag of its own — merge the tags instead");
        tags.addAlias(k.canonical(), tagId, kind, approve, "ADMIN");
        audit(tagId, admin, approve ? "ALIAS_APPROVE" : "ALIAS_PROPOSE", Map.of("alias", k.canonical(), "kind", kind));
        if (approve) reindexTag(tagId);
    }

    public boolean approveAlias(String aliasKey, UUID admin) {
        Map<String, Object> row = jdbc.queryForList("SELECT tag_id FROM tag_aliases WHERE alias_key = :a", Map.of("a", aliasKey)).stream().findFirst().orElse(null);
        if (row == null) return false;
        long tagId = ((Number) row.get("tag_id")).longValue();
        jdbc.update("UPDATE tag_aliases SET approved = true WHERE alias_key = :a", Map.of("a", aliasKey));
        audit(tagId, admin, "ALIAS_APPROVE", Map.of("alias", aliasKey));
        tags.invalidateBanned();
        reindexTag(tagId);
        return true;
    }

    public boolean rejectAlias(String aliasKey, UUID admin) {
        List<Long> t = jdbc.queryForList("SELECT tag_id FROM tag_aliases WHERE alias_key = :a", Map.of("a", aliasKey), Long.class);
        int n = jdbc.update("DELETE FROM tag_aliases WHERE alias_key = :a", Map.of("a", aliasKey));
        if (n > 0 && !t.isEmpty()) audit(t.get(0), admin, "ALIAS_REJECT", Map.of("alias", aliasKey));
        tags.invalidateBanned();
        return n > 0;
    }

    public void setDescription(long tagId, Map<String, String> description, UUID admin) {
        try {
            jdbc.update("UPDATE tags SET description = CAST(:d AS jsonb), updated_at = now() WHERE id = :t", Map.of("d", mapper.writeValueAsString(description), "t", tagId));
        } catch (Exception e) { throw new IllegalArgumentException("bad description"); }
        audit(tagId, admin, "DESCRIPTION", Map.of("languages", description.keySet().toString()));
    }

    void reindexTag(long tagId) {
        jdbc.queryForList("SELECT content_id FROM content_tags WHERE tag_id = :t LIMIT 5000", Map.of("t", tagId), UUID.class).forEach(id -> sync.contentChanged(id, "TAG_ALIAS"));
    }

    public void audit(Long tagId, UUID admin, String action, Map<String, ?> details) {
        try {
            jdbc.update("INSERT INTO tag_admin_audit (tag_id, admin_id, action, details) VALUES (:t, :a, :x, CAST(:d AS jsonb))",
                    new MapSqlParameterSource("t", tagId).addValue("a", admin == null ? new UUID(0, 0) : admin).addValue("x", action).addValue("d", mapper.writeValueAsString(details)));
        } catch (Exception e) { log.warn("[TAGS] audit write failed for {}: {}", action, e.getMessage()); }
    }

    public List<Map<String, Object>> auditLog(Long tagId, int limit) {
        return jdbc.queryForList("SELECT id, tag_id, admin_id, action, details::text AS details, created_at FROM tag_admin_audit WHERE (:t::bigint IS NULL OR tag_id = :t) ORDER BY id DESC LIMIT :n",
                new MapSqlParameterSource("t", tagId).addValue("n", Math.min(limit, 200)));
    }

    private static String nz(String s) { return s == null ? "" : s; }
}
