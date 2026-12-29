package ak.dev.nibras.app.search.index;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.util.*;

/**
 * PostgreSQL full-text + trigram implementation of {@link SearchEngine}.
 *
 * <p>The application normalizer ({@code TextNormalizer}) runs on both sides, and the {@code simple} configuration only
 * splits on word boundaries, so Arabic, Sorani, Kurmanji and English behave identically. Every item is stored in two
 * tsvectors — strict and loose — with the spec's field boosts mapped to the four weight classes:
 * A = tags, B = caption, C = on-screen text and speech, D = alt text and place.</p>
 *
 * <p>Only {@code moderation_state = 'APPROVED'} rows are ever written, and every query re-states that predicate, so a row
 * that somehow exists in another state is still never returned.</p>
 */
@Slf4j
@Component
public class PgSearchEngine implements SearchEngine {

    /** ts_rank_cd weights in {D, C, B, A} order. */
    private static final String WEIGHTS = "'{0.1, 0.35, 0.65, 1.0}'";
    private static final String SELECT_COLS = "sd.content_type, sd.content_id, sd.author_id, sd.post_type, sd.language, sd.caption_text, sd.tags_text, "
            + "sd.ocr_text, sd.asr_text, sd.alt_text, sd.place_text, sd.published_at, sd.thumbnail_url, sd.duration_sec, "
            + "sd.quality_score, sd.spam_score, sd.spam_reasons, sd.dup_key, sd.enrichment_state::text AS enrichment_state";

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private volatile Boolean trigram;

    public PgSearchEngine(NamedParameterJdbcTemplate jdbc, ObjectMapper mapper) { this.jdbc = jdbc; this.mapper = mapper; }

    // ── write side ──────────────────────────────────────────────────────────────

    @Override
    public void upsert(IndexDocument d) {
        String sql = "INSERT INTO search_documents (content_type, content_id, author_id, version, post_type, language, language_conf, "
                + "caption_text, tags_text, ocr_text, asr_text, alt_text, place_text, tsv_strict, tsv_loose, visibility, moderation_state, "
                + "published_at, thumbnail_url, duration_sec, quality_score, spam_score, spam_reasons, dup_key, enrichment_state, indexed_at) VALUES ("
                + ":type, :id, :author, :version, :ptype, :lang, :langConf, :caption, :tags, :ocr, :asr, :alt, :place, "
                + "setweight(to_tsvector('simple', :tagsS), 'A') || setweight(to_tsvector('simple', :capS), 'B') || setweight(to_tsvector('simple', :ocrS), 'C') || setweight(to_tsvector('simple', :altS), 'D'), "
                + "setweight(to_tsvector('simple', :tagsL), 'A') || setweight(to_tsvector('simple', :capL), 'B') || setweight(to_tsvector('simple', :ocrL), 'C') || setweight(to_tsvector('simple', :altL), 'D'), "
                + ":vis, 'APPROVED', :published, :thumb, :dur, :quality, :spam, :reasons, :dup, CAST(:enr AS jsonb), now()) "
                + "ON CONFLICT (content_type, content_id) DO UPDATE SET author_id = EXCLUDED.author_id, version = EXCLUDED.version, post_type = EXCLUDED.post_type, "
                + "language = EXCLUDED.language, language_conf = EXCLUDED.language_conf, caption_text = EXCLUDED.caption_text, tags_text = EXCLUDED.tags_text, "
                + "ocr_text = EXCLUDED.ocr_text, asr_text = EXCLUDED.asr_text, alt_text = EXCLUDED.alt_text, place_text = EXCLUDED.place_text, "
                + "tsv_strict = EXCLUDED.tsv_strict, tsv_loose = EXCLUDED.tsv_loose, visibility = EXCLUDED.visibility, moderation_state = 'APPROVED', "
                + "published_at = EXCLUDED.published_at, thumbnail_url = EXCLUDED.thumbnail_url, duration_sec = EXCLUDED.duration_sec, "
                + "quality_score = EXCLUDED.quality_score, spam_score = EXCLUDED.spam_score, spam_reasons = EXCLUDED.spam_reasons, dup_key = EXCLUDED.dup_key, "
                + "enrichment_state = EXCLUDED.enrichment_state, indexed_at = now() "
                + "WHERE search_documents.version <= EXCLUDED.version "      // idempotent: an older event never overwrites a newer document
                + "RETURNING (xmax = 0) AS inserted";
        String enr;
        try { enr = mapper.writeValueAsString(d.enrichmentState() == null ? Map.of() : d.enrichmentState()); } catch (Exception e) { enr = "{}"; }
        MapSqlParameterSource p = new MapSqlParameterSource().addValue("type", d.contentType()).addValue("id", d.contentId())
                .addValue("author", d.authorId()).addValue("version", d.version()).addValue("ptype", d.postType()).addValue("lang", d.language())
                .addValue("langConf", d.languageConfidence()).addValue("caption", d.caption()).addValue("tags", d.tagsText()).addValue("ocr", d.ocr())
                .addValue("asr", d.asr()).addValue("alt", d.alt()).addValue("place", d.place())
                .addValue("tagsS", nz(d.tagsStrict())).addValue("capS", nz(d.captionStrict())).addValue("ocrS", nz(d.ocrAsrStrict())).addValue("altS", nz(d.altPlaceStrict()))
                .addValue("tagsL", nz(d.tagsLoose())).addValue("capL", nz(d.captionLoose())).addValue("ocrL", nz(d.ocrAsrLoose())).addValue("altL", nz(d.altPlaceLoose()))
                .addValue("vis", d.visibility()).addValue("published", Timestamp.from(d.publishedAt())).addValue("thumb", d.thumbnailUrl())
                .addValue("dur", d.durationSec()).addValue("quality", d.quality()).addValue("spam", d.spam()).addValue("reasons", d.spamReasons())
                .addValue("dup", d.dupKey()).addValue("enr", enr);
        List<Boolean> inserted = jdbc.query(sql, p, (rs, i) -> rs.getBoolean(1));
        if (!inserted.isEmpty() && inserted.get(0)) addVocabulary(d);
    }

    private void addVocabulary(IndexDocument d) {
        Set<String> terms = new LinkedHashSet<>();
        for (String s : new String[]{d.tagsStrict(), d.captionStrict(), d.tagsLoose(), d.captionLoose()}) {
            if (s == null) continue;
            for (String t : s.split(" ")) if (t.length() >= 3 && t.length() <= 40) terms.add(t);
        }
        if (terms.isEmpty()) return;
        List<MapSqlParameterSource> batch = new ArrayList<>();
        for (String t : terms) batch.add(new MapSqlParameterSource("t", t));
        jdbc.batchUpdate("INSERT INTO search_vocab (term, df) VALUES (:t, 1) ON CONFLICT (term) DO UPDATE SET df = search_vocab.df + 1",
                batch.toArray(new MapSqlParameterSource[0]));
    }

    @Override
    public void delete(String contentType, UUID contentId) {
        jdbc.update("DELETE FROM search_documents WHERE content_type = :t AND content_id = :id", Map.of("t", contentType, "id", contentId));
    }

    // ── read side ───────────────────────────────────────────────────────────────

    @Override
    public List<Candidate> searchCandidates(EngineQuery q) {
        String strictQ = tsquery(q.strictTokens(), q.phrases(), q.excludes(), q.stage() != Stage.STRICT_AND, false);
        String looseQ = tsquery(q.looseTokens(), loosePhrases(q.phrases()), q.excludes().stream().map(ak.dev.nibras.app.search.text.TextNormalizer::looseOfStrict).toList(),
                q.stage() != Stage.STRICT_AND, false);
        String fuzzyQ = q.stage() == Stage.FUZZY && !q.fuzzyTerms().isEmpty() ? orQuery(q.fuzzyTerms()) : "";
        boolean hasLex = !strictQ.isEmpty() || !looseQ.isEmpty();
        boolean hasTags = q.tagIds() != null && !q.tagIds().isEmpty();
        if (!hasLex && !hasTags && fuzzyQ.isEmpty()) return List.of();

        MapSqlParameterSource p = new MapSqlParameterSource().addValue("lim", q.limit());
        StringBuilder rank = new StringBuilder();
        List<String> any = new ArrayList<>();
        if (!strictQ.isEmpty()) {
            p.addValue("qs", strictQ);
            rank.append("ts_rank_cd(").append(WEIGHTS).append(", sd.tsv_strict, to_tsquery('simple', :qs), 32) AS rs");
            any.add("sd.tsv_strict @@ to_tsquery('simple', :qs)");
        } else rank.append("0::float4 AS rs");
        rank.append(", ");
        if (!looseQ.isEmpty()) {
            p.addValue("ql", looseQ);
            rank.append("ts_rank_cd(").append(WEIGHTS).append(", sd.tsv_loose, to_tsquery('simple', :ql), 32) AS rl");
            any.add("sd.tsv_loose @@ to_tsquery('simple', :ql)");
        } else rank.append("0::float4 AS rl");
        rank.append(", ");
        if (!fuzzyQ.isEmpty()) {
            p.addValue("qf", fuzzyQ);
            rank.append("GREATEST(ts_rank_cd(").append(WEIGHTS).append(", sd.tsv_strict, to_tsquery('simple', :qf), 32), ts_rank_cd(")
                    .append(WEIGHTS).append(", sd.tsv_loose, to_tsquery('simple', :qf), 32)) AS rf");
            any.add("sd.tsv_strict @@ to_tsquery('simple', :qf) OR sd.tsv_loose @@ to_tsquery('simple', :qf)");
        } else rank.append("0::float4 AS rf");
        rank.append(", ");
        if (hasTags) {
            p.addValue("tagIds", q.tagIds());
            rank.append("(SELECT min(ct.position) FROM content_tags ct WHERE ct.content_type = sd.content_type AND ct.content_id = sd.content_id AND ct.tag_id IN (:tagIds)) AS tag_pos");
            any.add("EXISTS (SELECT 1 FROM content_tags ct2 WHERE ct2.content_type = sd.content_type AND ct2.content_id = sd.content_id AND ct2.tag_id IN (:tagIds))");
        } else rank.append("NULL::smallint AS tag_pos");

        StringBuilder where = new StringBuilder("sd.moderation_state = 'APPROVED' AND (" + String.join(" OR ", any.stream().map(s -> "(" + s + ")").toList()) + ")");
        if (q.contentTypes() != null && !q.contentTypes().isEmpty()) { where.append(" AND sd.content_type IN (:types)"); p.addValue("types", q.contentTypes()); }
        if (q.postTypes() != null && !q.postTypes().isEmpty()) { where.append(" AND sd.post_type IN (:ptypes)"); p.addValue("ptypes", q.postTypes()); }
        if (q.since() != null) { where.append(" AND sd.published_at >= :since"); p.addValue("since", Timestamp.from(q.since())); }
        if (q.language() != null && !q.language().isBlank()) { where.append(" AND sd.language = :lang"); p.addValue("lang", q.language()); }
        // hidden / blocked authors are cut in SQL for efficiency; the visibility gate repeats the check authoritatively afterwards
        where.append(" AND NOT EXISTS (SELECT 1 FROM user_search_settings uss WHERE uss.user_id = sd.author_id AND uss.hidden_from_search)");
        if (q.viewer() != null) {
            where.append(" AND NOT EXISTS (SELECT 1 FROM user_blocks b WHERE (b.blocker_id = :viewer AND b.blocked_id = sd.author_id) OR (b.blocker_id = sd.author_id AND b.blocked_id = :viewer))");
            p.addValue("viewer", q.viewer());
        }

        // output aliases cannot be used inside an ORDER BY expression, so the ranking happens in an outer query
        String sql = "SELECT * FROM (SELECT " + SELECT_COLS + ", " + rank + " FROM search_documents sd WHERE " + where
                + ") hits ORDER BY GREATEST(rs, rl * 0.7, rf * 0.45) DESC, published_at DESC LIMIT :lim";
        return jdbc.query(sql, p, (rs, i) -> new Candidate(rs.getString("content_type"), rs.getObject("content_id", UUID.class),
                rs.getObject("author_id", UUID.class), rs.getString("post_type"), rs.getString("language"), rs.getString("caption_text"),
                rs.getString("tags_text"), rs.getString("ocr_text"), rs.getString("asr_text"), rs.getString("alt_text"), rs.getString("place_text"),
                rs.getTimestamp("published_at").toInstant(), rs.getString("thumbnail_url"), (Integer) rs.getObject("duration_sec"),
                rs.getDouble("quality_score"), rs.getDouble("spam_score"), rs.getString("spam_reasons"), rs.getString("dup_key"), readMap(rs.getString("enrichment_state")),
                rs.getDouble("rs"), rs.getDouble("rl"), rs.getDouble("rf"), (Integer) rs.getObject("tag_pos") == null ? null : ((Number) rs.getObject("tag_pos")).intValue(),
                q.stage().name()));
    }

    @Override
    public List<Candidate> byAuthor(UUID author, UUID viewer, int limit) {
        MapSqlParameterSource p = new MapSqlParameterSource("a", author).addValue("lim", limit);
        String block = "";
        if (viewer != null) {
            block = " AND NOT EXISTS (SELECT 1 FROM user_blocks b WHERE (b.blocker_id = :viewer AND b.blocked_id = sd.author_id) OR (b.blocker_id = sd.author_id AND b.blocked_id = :viewer))";
            p.addValue("viewer", viewer);
        }
        return jdbc.query("SELECT " + SELECT_COLS + ", 0::float4 AS rs, 0::float4 AS rl, 0::float4 AS rf, NULL::smallint AS tag_pos FROM search_documents sd "
                + "WHERE sd.moderation_state = 'APPROVED' AND sd.author_id = :a" + block
                + " AND NOT EXISTS (SELECT 1 FROM user_search_settings uss WHERE uss.user_id = sd.author_id AND uss.hidden_from_search) ORDER BY sd.published_at DESC LIMIT :lim", p,
                (rs, i) -> new Candidate(rs.getString("content_type"), rs.getObject("content_id", UUID.class), rs.getObject("author_id", UUID.class), rs.getString("post_type"),
                        rs.getString("language"), rs.getString("caption_text"), rs.getString("tags_text"), rs.getString("ocr_text"), rs.getString("asr_text"), rs.getString("alt_text"),
                        rs.getString("place_text"), rs.getTimestamp("published_at").toInstant(), rs.getString("thumbnail_url"), (Integer) rs.getObject("duration_sec"),
                        rs.getDouble("quality_score"), rs.getDouble("spam_score"), rs.getString("spam_reasons"), rs.getString("dup_key"), readMap(rs.getString("enrichment_state")),
                        0, 0, 0, null, "AUTHOR"));
    }

    @Override
    public long countByTag(long tagId) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM content_tags ct JOIN search_documents sd ON sd.content_type = ct.content_type AND sd.content_id = ct.content_id "
                + "WHERE ct.tag_id = :t AND sd.moderation_state = 'APPROVED' AND" + ak.dev.nibras.app.user.privacy.PrivateAccountSql.SD_AUTHOR_NOT_PRIVATE, Map.of("t", tagId), Long.class);
        return n == null ? 0 : n;
    }

    @Override
    public List<String> similarTerms(String term, int limit, double minSimilarity) {
        if (!trigramAvailable() || term == null || term.length() < 3) return List.of();
        return jdbc.queryForList("SELECT term FROM search_vocab WHERE term % :t AND similarity(term, :t) >= :min ORDER BY similarity(term, :t) DESC, df DESC LIMIT :lim",
                new MapSqlParameterSource("t", term).addValue("min", minSimilarity).addValue("lim", limit), String.class);
    }

    @Override
    public Map<String, Integer> documentFrequency(List<String> terms) {
        if (terms.isEmpty()) return Map.of();
        Map<String, Integer> out = new HashMap<>();
        jdbc.query("SELECT term, df FROM search_vocab WHERE term IN (:t)", Map.of("t", terms), rs -> { out.put(rs.getString(1), rs.getInt(2)); });
        return out;
    }

    @Override
    public long documentCount() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM search_documents", Map.of(), Long.class);
        return n == null ? 0 : n;
    }

    @Override
    public Health health() {
        try {
            long n = documentCount();
            return new Health(true, "postgres-fts+trgm", n, trigramAvailable(), null);
        } catch (Exception e) {
            return new Health(false, "postgres-fts+trgm", 0, false, e.getMessage());
        }
    }

    private boolean trigramAvailable() {
        if (trigram == null) {
            try {
                Integer n = jdbc.queryForObject("SELECT count(*) FROM pg_extension WHERE extname = 'pg_trgm'", Map.of(), Integer.class);
                trigram = n != null && n > 0;
            } catch (Exception e) { trigram = false; }
        }
        return trigram;
    }

    // ── tsquery building (tokens are \p{L}\p{N} only after normalization; quoting is belt and braces) ──

    static String tsquery(List<String> tokens, List<String> phrases, List<String> excludes, boolean or, boolean prefixLast) {
        List<String> pos = new ArrayList<>();
        for (String t : tokens) { String q = lex(t); if (q != null) pos.add(q); }
        List<String> phraseParts = new ArrayList<>();
        for (String ph : phrases) {
            List<String> w = new ArrayList<>();
            for (String t : ph.split(" ")) { String q = lex(t); if (q != null) w.add(q); }
            if (!w.isEmpty()) phraseParts.add("(" + String.join(" <-> ", w) + ")");
        }
        if (pos.isEmpty() && phraseParts.isEmpty()) return "";
        List<String> all = new ArrayList<>(phraseParts);
        all.addAll(pos);
        String body = String.join(or ? " | " : " & ", all);
        // phrases are required even when the rest relaxes to OR
        if (or && !phraseParts.isEmpty() && !pos.isEmpty()) {
            String req = phraseParts.size() == 1 ? phraseParts.get(0) : "(" + String.join(" & ", phraseParts) + ")";
            body = req + " & (" + String.join(" | ", pos) + ")";
        }
        StringBuilder sb = new StringBuilder(body);
        for (String e : excludes) { String q = lex(e); if (q != null) sb.append(" & !").append(q); }
        return sb.toString();
    }

    static String orQuery(List<String> terms) {
        List<String> parts = new ArrayList<>();
        for (String t : terms) { String q = lex(t); if (q != null) parts.add(q); }
        return String.join(" | ", parts);
    }

    private static List<String> loosePhrases(List<String> phrases) {
        List<String> out = new ArrayList<>();
        for (String p : phrases) out.add(ak.dev.nibras.app.search.text.TextNormalizer.loose(p));
        return out;
    }

    /** One lexeme, quoted; null when it has no letter/digit (defensive — the normalizer already guarantees it). */
    static String lex(String t) {
        if (t == null) return null;
        StringBuilder sb = new StringBuilder();
        t.codePoints().filter(cp -> Character.isLetterOrDigit(cp) || Character.getType(cp) == Character.NON_SPACING_MARK).forEach(sb::appendCodePoint);
        return sb.length() == 0 ? null : "'" + sb + "'";
    }

    private static String nz(String s) { return s == null ? "" : s; }

    @SuppressWarnings("unchecked")
    private Map<String, String> readMap(String json) {
        try { return json == null ? Map.of() : mapper.readValue(json, Map.class); } catch (Exception e) { return Map.of(); }
    }
}
