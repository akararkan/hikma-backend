package ak.dev.nibras.app.feed.reels;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/** UTC timestamp / nullable-column helpers for the Reels stores (same contract as the feed stores' helper). */
final class ReelDb {

    private ReelDb() { }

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
}
