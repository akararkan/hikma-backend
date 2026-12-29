package ak.dev.nibras.app.research.identifier;

import liquibase.change.custom.CustomTaskChange;
import liquibase.database.Database;
import liquibase.database.jvm.JdbcConnection;
import liquibase.exception.CustomChangeException;
import liquibase.exception.ValidationErrors;
import liquibase.resource.ResourceAccessor;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Change set 036: gives every paper that still has an {@code IRC-…} code its {@link NibrasCode}.
 *
 * <ul>
 *   <li>Computed in Java, so there is one implementation of the code.</li>
 *   <li>The old code is kept in {@code legacy_irc_id}; the change set's rollback puts it back.</li>
 *   <li>Pages by id (a keyset cursor, no OFFSET), 500 rows at a time. Parameters only.</li>
 *   <li>Logs counts only, never titles.</li>
 * </ul>
 */
public class NibrasCodeBackfill implements CustomTaskChange {

    static final int PAGE = 500;
    static final UUID FIRST = new UUID(0L, 0L);

    static final String SELECT_PAGE = """
            SELECT id, irc_sequence_number FROM researches
             WHERE id > ? AND irc_sequence_number IS NOT NULL
               AND (irc_id IS NULL OR irc_id NOT LIKE 'NIBRAS-%')
             ORDER BY id
             LIMIT ?""";

    static final String UPDATE_ONE = """
            UPDATE researches SET legacy_irc_id = irc_id, irc_id = ?
             WHERE id = ? AND (irc_id IS NULL OR irc_id NOT LIKE 'NIBRAS-%')""";

    private int updated;

    @Override
    public void execute(Database database) throws CustomChangeException {
        if (!(database.getConnection() instanceof JdbcConnection jdbc)) {
            throw new CustomChangeException("Nibras codes need a JDBC connection");
        }
        Connection c = jdbc.getUnderlyingConnection();
        try (PreparedStatement select = c.prepareStatement(SELECT_PAGE);
             PreparedStatement update = c.prepareStatement(UPDATE_ONE)) {
            UUID after = FIRST;
            while (true) {
                List<UUID> ids = new ArrayList<>(PAGE);
                List<Long> seqs = new ArrayList<>(PAGE);
                select.setObject(1, after);
                select.setInt(2, PAGE);
                try (ResultSet rs = select.executeQuery()) {
                    while (rs.next()) {
                        ids.add(rs.getObject(1, UUID.class));
                        seqs.add(rs.getLong(2));
                    }
                }
                if (ids.isEmpty()) break;
                for (int i = 0; i < ids.size(); i++) {
                    update.setString(1, NibrasCode.of(seqs.get(i)));
                    update.setObject(2, ids.get(i));
                    update.addBatch();
                }
                for (int n : update.executeBatch()) if (n > 0) updated += n;
                after = ids.get(ids.size() - 1);
                if (ids.size() < PAGE) break;
            }
        } catch (SQLException e) {
            throw new CustomChangeException("Could not give papers their Nibras codes", e);
        }
    }

    @Override
    public String getConfirmationMessage() {
        return "Gave " + updated + " paper(s) their Nibras code";
    }

    @Override public void setUp() { }
    @Override public void setFileOpener(ResourceAccessor resourceAccessor) { }
    @Override public ValidationErrors validate(Database database) { return new ValidationErrors(); }

    int updatedCount() { return updated; }
}
