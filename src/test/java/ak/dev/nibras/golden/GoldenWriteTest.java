package ak.dev.nibras.golden;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.core.ResolvableType;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.repository.Repository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Write-path proof of every Spring Data JDBC aggregate mapping, on real rows.
 *
 * <p>For up to three stored aggregates per repository, inside a rolled-back
 * transaction: (1) {@code update()} it unchanged, (2) delete it and
 * {@code insert()} the very object that was loaded. After each step the table
 * is compared with its original content, column by column. A correct mapping
 * leaves everything identical except bookkeeping columns (update timestamps,
 * version); any other changed column is a property that is not written the
 * way it is read.</p>
 */
@EnabledIfEnvironmentVariable(named = "NIBRAS_GOLDEN_DB_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "NIBRAS_GOLDEN_WRITE_OUT", matches = ".+")
@SpringBootTest
class GoldenWriteTest {

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> System.getenv("NIBRAS_GOLDEN_DB_URL"));
        r.add("spring.data.redis.database", () -> "7");
    }

    @MockitoBean(name = "taskScheduler")
    ThreadPoolTaskScheduler scheduler;

    @Autowired ApplicationContext ctx;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txManager;

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void roundTripEveryAggregate() throws Exception {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        Map<String, Object> out = new TreeMap<>();
        int repos = 0;
        for (Repository bean : ctx.getBeansOfType(Repository.class).values()) {
            if (!(bean instanceof JdbcRepo repo)) continue;
            Class<?> iface = null;
            for (Class<?> i : bean.getClass().getInterfaces()) {
                if (JdbcRepo.class.isAssignableFrom(i) && i.getName().startsWith("ak.dev.nibras") && i != JdbcRepo.class) {
                    iface = i;
                }
            }
            if (iface == null) continue;
            Class<?> domain = ResolvableType.forClass(iface).as(Repository.class).getGeneric(0).resolve();
            String table = GoldenSupport.tableOf(domain);
            repos++;
            Map<String, Object> res = new LinkedHashMap<>();
            Long size = jdbc.queryForObject("select count(*) from \"" + table + "\"", Long.class);
            if (size == null || size == 0) {
                res.put("skipped", "empty table");
                out.put(iface.getSimpleName(), res);
                continue;
            }
            List<Object> samples = new ArrayList<>(repo.findAll(PageRequest.of(0, 3)).getContent());
            Set<String> updateChanged = new TreeSet<>();
            Set<String> reinsertChanged = new TreeSet<>();
            List<String> errors = new ArrayList<>();
            // each step gets its own freshly loaded copy: update() bumps a @Version in the object it is given
            List<Object> forReinsert = new ArrayList<>(repo.findAll(PageRequest.of(0, 3)).getContent());
            for (int n = 0; n < samples.size(); n++) {
                Object sample = samples.get(n);
                Object reinsertSample = n < forReinsert.size() ? forReinsert.get(n) : sample;
                tx.executeWithoutResult(status -> {
                    status.setRollbackOnly();
                    try {
                        List<String> before = snapshot(table);
                        repo.update(sample);
                        updateChanged.addAll(changedColumns(before, snapshot(table)));
                    } catch (Exception e) {
                        errors.add("update: " + root(e));
                    }
                });
                tx.executeWithoutResult(status -> {
                    status.setRollbackOnly();
                    try {
                        List<String> before = snapshot(table);
                        // FK triggers off for this transaction only, so a referenced row can be re-created
                        jdbc.execute("set local session_replication_role = replica");
                        repo.delete(reinsertSample);
                        repo.insert(reinsertSample);
                        reinsertChanged.addAll(changedColumns(before, snapshot(table)));
                    } catch (Exception e) {
                        errors.add("reinsert: " + root(e));
                    }
                });
            }
            res.put("samples", samples.size());
            res.put("updateChanged", updateChanged);
            res.put("reinsertChanged", reinsertChanged);
            if (!errors.isEmpty()) res.put("errors", errors);
            out.put(iface.getSimpleName(), res);
        }
        File target = new File(System.getenv("NIBRAS_GOLDEN_WRITE_OUT"));
        GoldenSupport.JSON.writeValue(target, out);
        System.out.println("[GOLDEN-WRITE] repositories=" + repos + " -> " + target);
    }

    private List<String> snapshot(String table) {
        return jdbc.query("select row_to_json(t)::text from \"" + table + "\" t", (rs, i) -> rs.getString(1));
    }

    /** Names of the columns that differ between two snapshots of one table ("<row>" = a row appeared/disappeared). */
    private static Set<String> changedColumns(List<String> before, List<String> after) throws Exception {
        List<String> gone = new ArrayList<>(before);
        List<String> added = new ArrayList<>(after);
        for (String row : after) gone.remove(row);
        for (String row : before) added.remove(row);
        Set<String> changed = new TreeSet<>();
        if (gone.size() != added.size()) {
            changed.add("<row count " + before.size() + " -> " + after.size() + ">");
            return changed;
        }
        for (int i = 0; i < gone.size(); i++) {
            JsonNode a = GoldenSupport.JSON.readTree(gone.get(i));
            // pair each vanished row with the new row that is closest to it
            JsonNode best = null;
            int bestDiff = Integer.MAX_VALUE;
            for (String cand : added) {
                JsonNode b = GoldenSupport.JSON.readTree(cand);
                int d = diff(a, b).size();
                if (d < bestDiff) {
                    bestDiff = d;
                    best = b;
                }
            }
            if (best != null) changed.addAll(diff(a, best));
        }
        return changed;
    }

    private static Set<String> diff(JsonNode a, JsonNode b) {
        Set<String> cols = new TreeSet<>();
        a.fieldNames().forEachRemaining(f -> {
            if (!a.get(f).equals(b.get(f))) cols.add(f);
        });
        return cols;
    }

    private static String root(Throwable t) {
        while (t.getCause() != null && t.getCause() != t) t = t.getCause();
        String msg = String.valueOf(t.getMessage()).replaceAll("\\s+", " ");
        return t.getClass().getSimpleName() + ": " + (msg.length() > 200 ? msg.substring(0, 200) : msg);
    }
}
