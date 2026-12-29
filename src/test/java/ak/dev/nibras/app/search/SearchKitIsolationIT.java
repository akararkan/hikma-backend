package ak.dev.nibras.app.search;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The search ITs must see ONLY their own fixtures: the shared development database holds hundreds of real documents, tags
 * and vocabulary rows, and a test must neither be changed by them nor touch them. {@link SearchKit} shadows every search
 * table with an empty TEMP twin inside its (always rolled-back) transaction — this proves it, from a second connection.
 */
class SearchKitIsolationIT {

    private static JdbcTemplate separateConnection() {
        return new JdbcTemplate(new DriverManagerDataSource(System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/irc"),
                System.getenv().getOrDefault("DB_USERNAME", "khi"), System.getenv().getOrDefault("DB_PASSWORD", "")));
    }

    private static long count(JdbcTemplate j, String table) { return j.queryForObject("SELECT count(*) FROM public." + table, Long.class); }

    @Test void theKitStartsEmptyAndNeverTouchesTheRealTables() {
        SearchKit k = SearchKit.open();                       // skips (assumption) when there is no local database
        try {
            JdbcTemplate real = separateConnection();
            long docsBefore = count(real, "search_documents"), tagsBefore = count(real, "tags"), vocabBefore = count(real, "search_vocab");

            for (String t : SearchKit.SEARCH_TABLES)
                assertEquals(0L, k.jdbc.getJdbcTemplate().queryForObject("SELECT count(*) FROM " + t, Long.class), t + " must start empty inside the kit");

            UUID id = k.add("iso-1", UUID.randomUUID(), "isolation probe #isolationprobe", "EMBEDDED", 1, 0, 0, 0, 0, 1);
            assertEquals(1L, k.jdbc.getJdbcTemplate().queryForObject("SELECT count(*) FROM search_documents", Long.class), "the kit sees exactly its own document");
            assertEquals(1, k.ids(k.search.search(null, k.req("isolation"))).size());
            assertEquals(id, k.ids(k.search.search(null, k.req("isolation"))).get(0));

            // the real tables are exactly as they were — before the transaction ends, and (below) after it is rolled back
            assertEquals(docsBefore, count(real, "search_documents"));
            assertEquals(tagsBefore, count(real, "tags"));
            assertEquals(vocabBefore, count(real, "search_vocab"));
        } finally {
            k.close();
        }
    }
}
