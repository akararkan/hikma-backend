package ak.dev.nibras.app.search.api;

import ak.dev.nibras.app.feed.store.ProfileLookup;
import ak.dev.nibras.app.search.text.TextNormalizer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

/**
 * People as a search type: handle and display-name matching with the same normalizer (so a Sorani name typed on an Arabic
 * keyboard still finds the person), kept in {@code search_people} by an incremental refresh. Blocked users, opted-out
 * accounts and inactive accounts are never returned.
 */
@Slf4j
@Service
public class PeopleSearch {

    private final NamedParameterJdbcTemplate jdbc;
    private final ProfileLookup profiles;

    public PeopleSearch(NamedParameterJdbcTemplate jdbc, ProfileLookup profiles) { this.jdbc = jdbc; this.profiles = profiles; }

    /** Upserts people changed since the last refresh (cursor kept in search_reindex_state). Returns rows written. */
    public int refresh(int batch) {
        Instant since = jdbc.query("SELECT updated_at FROM search_reindex_state WHERE id = 'people'", rs -> rs.next() ? rs.getTimestamp(1).toInstant() : Instant.EPOCH);
        Instant started = Instant.now();
        int total = 0;
        while (true) {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT u.id, u.username, u.fname, u.lname, u.is_enabled, u.deleted_at, u.suspended_until, "
                            + "p.display_name, COALESCE((SELECT hidden_from_search FROM user_search_settings s WHERE s.user_id = u.id), false) AS hidden "
                            + "FROM users u LEFT JOIN user_profiles p ON p.user_id = u.id "
                            + "WHERE GREATEST(u.updated_at, COALESCE(p.updated_at, u.updated_at)) >= :since ORDER BY u.id LIMIT :n OFFSET :o",
                    new MapSqlParameterSource("since", Timestamp.from(since)).addValue("n", batch).addValue("o", total));
            if (rows.isEmpty()) break;
            List<MapSqlParameterSource> ups = new ArrayList<>();
            List<Object> gone = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                String username = (String) r.get("username");
                // A deleted (or erased) account has no row at all — not a non-searchable one carrying its old / anonymized name.
                if (r.get("deleted_at") != null) { gone.add(r.get("id")); continue; }
                if (username == null) continue;
                String name = r.get("display_name") != null && !((String) r.get("display_name")).isBlank() ? (String) r.get("display_name")
                        : ((r.get("fname") == null ? "" : r.get("fname")) + " " + (r.get("lname") == null ? "" : r.get("lname"))).trim();
                boolean enabled = Boolean.TRUE.equals(r.get("is_enabled")) && r.get("deleted_at") == null && !Boolean.TRUE.equals(r.get("hidden"));
                Object susp = r.get("suspended_until");
                if (susp instanceof Timestamp t && t.toInstant().isAfter(Instant.now())) enabled = false;
                ups.add(new MapSqlParameterSource("u", r.get("id")).addValue("un", username).addValue("dn", name)
                        .addValue("hk", TextNormalizer.strict(username).replace(" ", "")).addValue("ns", TextNormalizer.strict(name))
                        .addValue("nl", TextNormalizer.loose(name)).addValue("s", enabled));
            }
            if (!gone.isEmpty()) jdbc.update("DELETE FROM search_people WHERE user_id IN (:ids)", Map.of("ids", gone));
            jdbc.batchUpdate("INSERT INTO search_people (user_id, username, display_name, handle_key, name_strict, name_loose, searchable, updated_at) "
                    + "VALUES (:u, :un, :dn, :hk, :ns, :nl, :s, now()) ON CONFLICT (user_id) DO UPDATE SET username = EXCLUDED.username, "
                    + "display_name = EXCLUDED.display_name, handle_key = EXCLUDED.handle_key, name_strict = EXCLUDED.name_strict, "
                    + "name_loose = EXCLUDED.name_loose, searchable = EXCLUDED.searchable, updated_at = now()", ups.toArray(new MapSqlParameterSource[0]));
            total += rows.size();
            if (rows.size() < batch) break;
        }
        jdbc.update("INSERT INTO search_reindex_state (id, state, processed, updated_at) VALUES ('people', 'IDLE', :n, :t) "
                        + "ON CONFLICT (id) DO UPDATE SET processed = search_reindex_state.processed + :n, updated_at = :t",
                new MapSqlParameterSource("n", total).addValue("t", Timestamp.from(started.minusSeconds(5))));
        return total;
    }

    public record Hit(UUID id, String username, String displayName, String matchedOn, double score) { }

    public List<Hit> search(List<String> strictTokens, List<String> looseTokens, List<String> mentions, UUID viewer, int limit) {
        List<String> handles = new ArrayList<>(mentions);
        if (handles.isEmpty() && strictTokens.size() == 1) handles.add(strictTokens.get(0));
        String nameLoose = String.join(" ", looseTokens);
        if (handles.isEmpty() && nameLoose.isBlank()) return List.of();
        String handle = handles.isEmpty() ? null : handles.get(0).replace(" ", "");
        MapSqlParameterSource p = new MapSqlParameterSource("nl", nameLoose).addValue("lim", limit);
        StringBuilder score = new StringBuilder(), how = new StringBuilder("'name'");
        List<String> any = new ArrayList<>();
        if (handle != null && !handle.isEmpty()) {
            p.addValue("h", handle).addValue("hp", like(handle) + "%");
            score.append("CASE WHEN handle_key = :h THEN 1.0 WHEN handle_key LIKE :hp THEN 0.8 ELSE 0.0 END");
            how = new StringBuilder("(CASE WHEN handle_key = :h OR handle_key LIKE :hp THEN 'handle' ELSE 'name' END)");
            any.add("handle_key LIKE :hp");
            any.add("handle_key % :h");
        } else score.append("0.0");
        if (!looseTokens.isEmpty()) {
            StringBuilder names = new StringBuilder("(");
            for (int i = 0; i < looseTokens.size(); i++) {
                if (i > 0) names.append(" AND ");
                names.append("name_loose LIKE :t").append(i);
                p.addValue("t" + i, "%" + like(looseTokens.get(i)) + "%");
            }
            any.add(names.append(")").toString());
        }
        String sim = (handle != null && !handle.isEmpty()) ? "GREATEST(similarity(name_loose, :nl), similarity(handle_key, :h))" : "similarity(name_loose, :nl)";
        StringBuilder sql = new StringBuilder("SELECT user_id, username, display_name, handle_key, " + score + " AS hs, " + sim + " AS sim, " + how + " AS how "
                + "FROM search_people sp WHERE searchable = true AND (" + String.join(" OR ", any) + ")");
        if (viewer != null) {
            sql.append(" AND NOT EXISTS (SELECT 1 FROM user_blocks b WHERE (b.blocker_id = :v AND b.blocked_id = sp.user_id) OR (b.blocker_id = sp.user_id AND b.blocked_id = :v))");
            p.addValue("v", viewer);
        }
        sql.append(" ORDER BY hs DESC, sim DESC, username ASC LIMIT :lim");
        List<Hit> hits = jdbc.query(sql.toString(), p, (rs, i) -> new Hit(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString("how"), rs.getDouble("hs") + rs.getDouble("sim")));
        // authoritative: inactive accounts are dropped even if the row is a few minutes behind
        Map<UUID, ProfileLookup.Profile> pr = profiles.bulk(hits.stream().map(Hit::id).toList());
        return hits.stream().filter(h -> pr.get(h.id()) != null && pr.get(h.id()).active()).toList();
    }

    private static String like(String s) { return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_"); }
}
