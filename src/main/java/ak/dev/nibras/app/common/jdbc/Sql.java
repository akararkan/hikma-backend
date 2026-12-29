package ak.dev.nibras.app.common.jdbc;

import java.util.Collection;
import java.util.UUID;

/**
 * Turns Java collections into the arrays PostgreSQL array predicates take.
 *
 * <p>Set membership is written {@code col = ANY(:ids)} with one array
 * parameter, not {@code col IN (:ids)} with one placeholder per element:</p>
 * <ul>
 *   <li>the statement text is the same for every list size, so the driver's
 *       prepared-statement cache and the server's plan are reused (an expanded
 *       IN list is a different statement for every size);</li>
 *   <li>an empty collection is valid — {@code = ANY('{}')} is simply false and
 *       {@code <> ALL('{}')} true — where {@code IN ()} is a syntax error.</li>
 * </ul>
 */
public final class Sql {

    private Sql() { }

    public static UUID[] uuids(Collection<UUID> values) {
        return values == null ? new UUID[0] : values.toArray(UUID[]::new);
    }

    public static Integer[] ints(Collection<Integer> values) {
        return values == null ? new Integer[0] : values.toArray(Integer[]::new);
    }

    public static Long[] longs(Collection<Long> values) {
        return values == null ? new Long[0] : values.toArray(Long[]::new);
    }

    public static String[] strings(Collection<String> values) {
        return values == null ? new String[0] : values.toArray(String[]::new);
    }

    /** Enum constants by name — how they are stored. */
    public static String[] names(Collection<? extends Enum<?>> values) {
        return values == null ? new String[0] : values.stream().map(Enum::name).toArray(String[]::new);
    }
}
