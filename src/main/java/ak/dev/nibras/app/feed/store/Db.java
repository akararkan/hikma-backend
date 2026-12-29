package ak.dev.nibras.app.feed.store;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * Time and nullable-column helpers for the feed stores. Every {@code timestamp(6)} column in
 * the feed tables holds UTC; values are always written explicitly (never via the server's
 * {@code LOCALTIMESTAMP} default) so they compare correctly whatever the database time zone.
 */
final class Db {

    private Db() { }

    static LocalDateTime ts(Instant i) { return i == null ? null : LocalDateTime.ofInstant(i, ZoneOffset.UTC); }

    static Instant inst(ResultSet rs, String col) throws SQLException {
        LocalDateTime t = rs.getObject(col, LocalDateTime.class);
        return t == null ? null : t.toInstant(ZoneOffset.UTC);
    }

    static UUID uuid(ResultSet rs, String col) throws SQLException {
        Object o = rs.getObject(col);
        return o == null ? null : (o instanceof UUID u ? u : UUID.fromString(o.toString()));
    }

    static Integer integer(ResultSet rs, String col) throws SQLException {
        int v = rs.getInt(col);
        return rs.wasNull() ? null : v;
    }

    static final UUID ZERO = new UUID(0, 0);
}
