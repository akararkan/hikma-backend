package ak.dev.nibras.app.moderation.text.store.jdbc;

import ak.dev.nibras.app.moderation.text.rules.TextMod;
import ak.dev.nibras.app.moderation.text.store.LexiconStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class JdbcLexiconStore implements LexiconStore {

    private final JdbcTemplate jdbc;

    public JdbcLexiconStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static Entry entry(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Entry(rs.getLong("id"), rs.getString("term"), rs.getString("lang"), rs.getString("category"), rs.getInt("severity"), rs.getString("match_kind"),
                rs.getBoolean("active"), Sql.uuid(rs, "added_by"), Sql.uuid(rs, "approved_by"), Sql.instant(rs, "added_at"));
    }

    private static Proposal proposal(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Proposal(rs.getLong("id"), rs.getString("term"), rs.getString("lang"), rs.getString("category"), rs.getInt("severity"), rs.getString("match_kind"),
                Sql.longObj(rs, "replaces_id"), rs.getString("state"), Sql.uuid(rs, "added_by"), Sql.instant(rs, "created_at"), Sql.uuid(rs, "decided_by"));
    }

    @Override
    public List<TextMod.LexEntry> activeEntries() {
        // the stored term is the reviewer's own spelling; prepareLexicon folds it the same way it folds the text
        return jdbc.query("SELECT term, lang, category, severity, match_kind FROM mod_lexicon WHERE active ORDER BY id",
                (rs, n) -> new TextMod.LexEntry(rs.getString("term"), rs.getString("lang"), rs.getString("category"), rs.getInt("severity"), rs.getString("match_kind")));
    }

    @Override
    public List<Entry> entries(boolean active, String lang, long afterId, int limit) {
        StringBuilder sql = new StringBuilder("SELECT id, term, lang, category, severity, match_kind, active, added_by, approved_by, added_at FROM mod_lexicon WHERE active = ? AND id > ? ");
        List<Object> args = new ArrayList<>(List.of(active, afterId));
        if (lang != null) {
            sql.append("AND lang = ? ");
            args.add(lang);
        }
        sql.append("ORDER BY id LIMIT ?");
        args.add(limit);
        return jdbc.query(sql.toString(), JdbcLexiconStore::entry, args.toArray());
    }

    @Override
    public List<Proposal> proposals(String state, String lang, long afterId, int limit) {
        StringBuilder sql = new StringBuilder("SELECT id, term, lang, category, severity, match_kind, replaces_id, state, added_by, created_at, decided_by FROM mod_lexicon_proposal WHERE state = ? AND id > ? ");
        List<Object> args = new ArrayList<>(List.of(state, afterId));
        if (lang != null) {
            sql.append("AND lang = ? ");
            args.add(lang);
        }
        sql.append("ORDER BY id LIMIT ?");
        args.add(limit);
        return jdbc.query(sql.toString(), JdbcLexiconStore::proposal, args.toArray());
    }

    @Override
    public long addProposal(String term, String lang, String category, int severity, String match, Long replacesId, UUID addedBy, Instant now) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            var ps = con.prepareStatement("INSERT INTO mod_lexicon_proposal (term, lang, category, severity, match_kind, replaces_id, added_by, created_at) VALUES (?,?,?,?,?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, term);
            ps.setString(2, lang);
            ps.setString(3, category);
            ps.setInt(4, severity);
            ps.setString(5, match);
            ps.setObject(6, replacesId);
            ps.setObject(7, addedBy);
            ps.setObject(8, Sql.ts(now));
            return ps;
        }, kh);
        Number id = kh.getKeys() == null ? null : (Number) kh.getKeys().get("id");
        return id == null ? -1 : id.longValue();
    }

    @Override
    public Optional<Proposal> findProposal(long id) {
        return jdbc.query("SELECT id, term, lang, category, severity, match_kind, replaces_id, state, added_by, created_at, decided_by FROM mod_lexicon_proposal WHERE id = ?",
                JdbcLexiconStore::proposal, id).stream().findFirst();
    }

    @Override
    public Optional<Entry> findEntry(long id) {
        return jdbc.query("SELECT id, term, lang, category, severity, match_kind, active, added_by, approved_by, added_at FROM mod_lexicon WHERE id = ?",
                JdbcLexiconStore::entry, id).stream().findFirst();
    }

    @Override
    @Transactional
    public boolean approve(long proposalId, UUID approver, String skeleton, Instant now) {
        Proposal p = jdbc.query("SELECT id, term, lang, category, severity, match_kind, replaces_id, state, added_by, created_at, decided_by FROM mod_lexicon_proposal WHERE id = ? FOR UPDATE",
                JdbcLexiconStore::proposal, proposalId).stream().findFirst().orElse(null);
        if (p == null || !p.state().equals("pending")) return false;
        if (p.addedBy().equals(approver)) throw new IllegalStateException("same_person");
        jdbc.update("UPDATE mod_lexicon_proposal SET state = 'approved', decided_by = ?, decided_at = ? WHERE id = ?", approver, Sql.ts(now), proposalId);
        // a disabled twin (same kind, language and skeleton) is re-activated instead of failing the unique key
        int updated = jdbc.update("UPDATE mod_lexicon SET term = ?, category = ?, severity = ?, active = true, added_by = ?, approved_by = ?, added_at = ?, disabled_by = NULL, disabled_at = NULL "
                + "WHERE match_kind = ? AND lang = ? AND skeleton = ?", p.term(), p.category(), p.severity(), p.addedBy(), approver, Sql.ts(now), p.match(), p.lang(), skeleton);
        Long twin = updated == 1 ? jdbc.queryForObject("SELECT id FROM mod_lexicon WHERE match_kind = ? AND lang = ? AND skeleton = ?", Long.class, p.match(), p.lang(), skeleton) : null;
        if (updated == 0) {
            jdbc.update("INSERT INTO mod_lexicon (term, skeleton, lang, category, severity, match_kind, active, added_by, approved_by, added_at) VALUES (?,?,?,?,?,?,true,?,?,?)",
                    p.term(), skeleton, p.lang(), p.category(), p.severity(), p.match(), p.addedBy(), approver, Sql.ts(now));
        }
        if (p.replacesId() != null && (twin == null || !twin.equals(p.replacesId()))) {
            jdbc.update("UPDATE mod_lexicon SET active = false, disabled_by = ?, disabled_at = ? WHERE id = ? AND active", approver, Sql.ts(now), p.replacesId());
        }
        return true;
    }

    @Override
    public boolean reject(long proposalId, UUID by, Instant now) {
        return jdbc.update("UPDATE mod_lexicon_proposal SET state = 'rejected', decided_by = ?, decided_at = ? WHERE id = ? AND state = 'pending' AND added_by <> ?",
                by, Sql.ts(now), proposalId, by) == 1;
    }

    @Override
    public boolean withdraw(long proposalId, UUID by) {
        return jdbc.update("DELETE FROM mod_lexicon_proposal WHERE id = ? AND state = 'pending' AND added_by = ?", proposalId, by) == 1;
    }

    @Override
    public boolean disable(long entryId, UUID by, Instant now) {
        return jdbc.update("UPDATE mod_lexicon SET active = false, disabled_by = ?, disabled_at = ? WHERE id = ? AND active", by, Sql.ts(now), entryId) == 1;
    }
}
