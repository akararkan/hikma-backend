package ak.dev.nibras.app.common.jdbc;

import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;

/**
 * Maps a row to an {@code Object[]} in select-list order — for aggregate /
 * reporting queries that return loose tuples ({@code List<Object[]>}).
 *
 * <p>Values arrive as the JDBC driver produces them, with the temporal types
 * normalised to {@code java.time} ({@code timestamp} → {@code LocalDateTime},
 * {@code date} → {@code LocalDate}). Text columns are {@code String}s — an enum
 * column is its name, not the enum constant — and PostgreSQL returns
 * {@code numeric} for {@code avg()} and for {@code sum()} over {@code bigint},
 * so such queries cast in SQL to the type the caller reads.</p>
 */
public class ObjectArrayRowMapper implements RowMapper<Object[]> {

    @Override
    public Object[] mapRow(ResultSet rs, int rowNum) throws SQLException {
        ResultSetMetaData md = rs.getMetaData();
        Object[] row = new Object[md.getColumnCount()];
        for (int i = 0; i < row.length; i++) {
            Object v = rs.getObject(i + 1);
            if (v instanceof Timestamp ts) v = ts.toLocalDateTime();
            else if (v instanceof java.sql.Date d) v = d.toLocalDate();
            row[i] = v;
        }
        return row;
    }
}
