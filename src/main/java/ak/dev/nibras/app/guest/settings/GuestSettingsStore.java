package ak.dev.nibras.app.guest.settings;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** JDBC access for the owner's guest switches and the one-time notice ({@code users} columns from migration 039). */
@Repository
public class GuestSettingsStore {

    /** The stored switches. */
    public record Switches(boolean guestVisible, boolean searchIndexable) {
        /** Search engines see an account only when guests may see it too (derived on read, never stored). */
        public boolean effectiveSearchIndexable() {
            return guestVisible && searchIndexable;
        }
    }

    /** What an update changed: values before and after. */
    public record Change(Switches before, Switches after) {
        public boolean changed() {
            return !before.equals(after);
        }
    }

    private final NamedParameterJdbcTemplate jdbc;

    public GuestSettingsStore(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Switches> read(UUID userId) {
        List<Switches> rows = jdbc.query(GuestSettingsQueries.S1_READ, new MapSqlParameterSource("me", userId.toString()),
                (rs, i) -> new Switches(rs.getBoolean(1), rs.getBoolean(2)));
        return rows.stream().findFirst();
    }

    /** A null argument leaves that switch as it is. Empty when the account does not exist. */
    public Optional<Change> update(UUID userId, Boolean guestVisible, Boolean searchIndexable) {
        MapSqlParameterSource p = new MapSqlParameterSource("me", userId.toString())
                .addValue("guest_visible", guestVisible).addValue("search_indexable", searchIndexable);
        List<Change> rows = jdbc.query(GuestSettingsQueries.S2_SET, p,
                (rs, i) -> new Change(new Switches(rs.getBoolean(1), rs.getBoolean(2)), new Switches(rs.getBoolean(3), rs.getBoolean(4))));
        return rows.stream().findFirst();
    }

    /** Marks the one-time notice as seen (the first time stays). */
    public void ackNotice(UUID userId) {
        jdbc.query(GuestSettingsQueries.S3_ACK, new MapSqlParameterSource("me", userId.toString()), rs -> {
            // the row is the answer; nothing to read
        });
    }

    public boolean noticeNeeded(UUID userId) {
        List<Boolean> rows = jdbc.query(GuestSettingsQueries.S4_NOTICE_NEEDED, new MapSqlParameterSource("me", userId.toString()),
                (rs, i) -> rs.getBoolean(1));
        return !rows.isEmpty() && rows.get(0);
    }
}
