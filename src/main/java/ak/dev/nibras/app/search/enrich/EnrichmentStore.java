package ak.dev.nibras.app.search.enrich;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Per-layer enrichment state (spec §5.2 step 7): PENDING, DONE, SKIPPED_LOW_QUALITY, FAILED — so ranking knows which layers exist. */
@Repository
public class EnrichmentStore {

    public record Layer(String layer, String state, String body, double confidence, String language, int attempts, String error) { }

    private final NamedParameterJdbcTemplate jdbc;

    public EnrichmentStore(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Map<String, Layer> layersOf(String type, UUID id) {
        Map<String, Layer> out = new HashMap<>();
        jdbc.query("SELECT layer, state, body, confidence, language, attempts, error FROM search_enrichment WHERE content_type = :t AND content_id = :id",
                Map.of("t", type, "id", id), rs -> {
                    out.put(rs.getString(1), new Layer(rs.getString(1), rs.getString(2), rs.getString(3), rs.getDouble(4), rs.getString(5), rs.getInt(6), rs.getString(7)));
                });
        return out;
    }

    public long maxUpdated(String type, UUID id) {
        Long v = jdbc.queryForObject("SELECT COALESCE(max(extract(epoch from updated_at) * 1000), 0)::bigint FROM search_enrichment WHERE content_type = :t AND content_id = :id",
                Map.of("t", type, "id", id), Long.class);
        return v == null ? 0 : v;
    }

    public void markPending(String type, UUID id, String layer) {
        save(type, id, layer, "PENDING", null, 0, null, null, false);
    }

    public void markDone(String type, UUID id, String layer, String languageOrNull, double confidence) {
        // LANGUAGE rows carry no body; they only record that the layer ran. Not a content change, so updated_at is untouched on a repeat.
        jdbc.update("INSERT INTO search_enrichment (content_type, content_id, layer, state, confidence, language) VALUES (:t, :id, :l, 'DONE', :c, :lang) "
                        + "ON CONFLICT (content_type, content_id, layer) DO UPDATE SET confidence = EXCLUDED.confidence, language = EXCLUDED.language "
                        + "WHERE search_enrichment.language IS DISTINCT FROM EXCLUDED.language OR search_enrichment.state <> 'DONE'",
                new MapSqlParameterSource("t", type).addValue("id", id).addValue("l", layer).addValue("c", confidence).addValue("lang", languageOrNull));
    }

    public void save(String type, UUID id, String layer, String state, String body, double confidence, String language, String error, boolean attempt) {
        jdbc.update("INSERT INTO search_enrichment (content_type, content_id, layer, state, body, confidence, language, attempts, error, updated_at) "
                        + "VALUES (:t, :id, :l, :s, :b, :c, :lang, :a, :e, now()) ON CONFLICT (content_type, content_id, layer) DO UPDATE SET "
                        + "state = EXCLUDED.state, body = EXCLUDED.body, confidence = EXCLUDED.confidence, language = EXCLUDED.language, "
                        + "attempts = search_enrichment.attempts + :a, error = EXCLUDED.error, updated_at = now()",
                new MapSqlParameterSource("t", type).addValue("id", id).addValue("l", layer).addValue("s", state).addValue("b", body)
                        .addValue("c", confidence).addValue("lang", language).addValue("a", attempt ? 1 : 0).addValue("e", error));
    }
}
