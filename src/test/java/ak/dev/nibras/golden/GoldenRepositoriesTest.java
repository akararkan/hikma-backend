package ak.dev.nibras.golden;

import ak.dev.nibras.golden.GoldenSupport.Db;
import com.fasterxml.jackson.core.type.TypeReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.core.ResolvableType;
import org.springframework.data.repository.Repository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.File;
import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Golden master of the relational repository layer.
 *
 * <p><b>record</b> (no {@code NIBRAS_GOLDEN_ARGS}): for every repository method,
 * synthesise arguments from real rows, invoke it in a rolled-back transaction
 * and write arguments + canonical results to {@code NIBRAS_GOLDEN_OUT}.<br>
 * <b>replay</b> ({@code NIBRAS_GOLDEN_ARGS} = a recorded file): invoke the same
 * methods with the recorded arguments and write the results, ready to diff.</p>
 *
 * <p>Must only ever point at a disposable copy of a database
 * ({@code NIBRAS_GOLDEN_DB_URL}); every call is rolled back regardless.</p>
 */
@EnabledIfEnvironmentVariable(named = "NIBRAS_GOLDEN_DB_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "NIBRAS_GOLDEN_OUT", matches = ".+")
@SpringBootTest
class GoldenRepositoriesTest {

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> System.getenv("NIBRAS_GOLDEN_DB_URL"));
        r.add("spring.data.redis.database", () -> "7");
    }

    /** No scheduled job may touch the database while results are being recorded. */
    @MockitoBean(name = "taskScheduler")
    ThreadPoolTaskScheduler scheduler;

    @Autowired ApplicationContext ctx;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txManager;

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void recordOrReplay() throws Exception {
        Db db = new Db(jdbc);
        TransactionTemplate tx = new TransactionTemplate(txManager);

        Map<String, Map<String, Object>> recorded = null;
        String argsFile = System.getenv("NIBRAS_GOLDEN_ARGS");
        if (argsFile != null && !argsFile.isBlank()) {
            Map<String, Object> root = GoldenSupport.JSON.readValue(new File(argsFile), new TypeReference<>() { });
            recorded = (Map<String, Map<String, Object>>) root.get("repos");
        }

        Map<String, Object> out = new TreeMap<>();
        List<String> skipped = new ArrayList<>();
        List<String> unrecorded = new ArrayList<>();

        Map<String, Repository> beans = ctx.getBeansOfType(Repository.class);
        List<Object[]> repos = new ArrayList<>();
        for (Repository bean : beans.values()) {
            Class<?> iface = repositoryInterface(bean);
            if (iface == null) continue;
            repos.add(new Object[]{iface, bean});
        }
        repos.sort(Comparator.comparing(r -> ((Class<?>) r[0]).getName()));

        for (Object[] r : repos) {
            Class<?> iface = (Class<?>) r[0];
            Object bean = r[1];
            ResolvableType rt = ResolvableType.forClass(iface).as(Repository.class);
            Class<?> domain = rt.getGeneric(0).resolve();
            Class<?> idType = rt.getGeneric(1).resolve();
            if (domain == null) continue;
            String table = GoldenSupport.tableOf(domain);
            List<Map<String, String>> rows = db.sampleRows(table);

            List<Method> methods = Arrays.stream(iface.getMethods())
                    .filter(m -> m.getDeclaringClass().getName().startsWith("ak.dev.nibras"))
                    .filter(m -> !Modifier.isStatic(m.getModifiers()) && !m.isSynthetic() && !m.isBridge())
                    .sorted(Comparator.comparing(GoldenRepositoriesTest::signature))
                    .collect(Collectors.toList());

            for (Method m : methods) {
                String key = iface.getSimpleName() + "#" + signature(m);
                List<List<Map<String, Object>>> argSets;
                if (recorded != null) {
                    Map<String, Object> rec = recorded.get(key);
                    if (rec == null) {
                        unrecorded.add(key);
                        continue;
                    }
                    argSets = (List<List<Map<String, Object>>>) rec.get("args");
                } else {
                    argSets = synthesise(db, table, rows, m);
                }
                if (argSets == null) {
                    skipped.add(key);
                    continue;
                }
                System.out.println("[GOLDEN-CALL] " + key);
                out.put(key, invokeAll(tx, bean, m, argSets));
            }

            // the inherited CRUD surface: proves the full column mapping of the aggregate on read
            Method count = find(iface, "count");
            if (count != null) {
                out.put(iface.getSimpleName() + "#std:count()", invokeAll(tx, bean, count, List.of(List.of())));
            }
            Long size = jdbc.queryForObject("select count(*) from \"" + table + "\"", Long.class);
            Method findAll = find(iface, "findAll");
            if (findAll != null && size != null && size <= 300 && db.hasTable(table)) {
                Map<String, Object> res = invokeAll(tx, bean, findAll, List.of(List.of()));
                sortResults(res);
                out.put(iface.getSimpleName() + "#std:findAll()", res);
            }
            Method findById = find(iface, "findById", Object.class);
            Method existsById = find(iface, "existsById", Object.class);
            if (findById != null && idType != null && !rows.isEmpty()) {
                String stdKey = iface.getSimpleName() + "#std:findById(id)";
                List<List<Map<String, Object>>> argSets = null;
                if (recorded != null) {
                    Map<String, Object> rec = recorded.get(stdKey);
                    if (rec != null) argSets = (List<List<Map<String, Object>>>) rec.get("args");
                } else {
                    argSets = new ArrayList<>();
                    String idName = idFieldName(domain);
                    int v = 0;
                    for (Map<String, String> row : rows) {
                        Map<String, String> aliased = new LinkedHashMap<>(row);
                        String idCol = idColumn(domain);
                        if (idCol != null && row.containsKey(idCol)) aliased.put(GoldenSupport.snake(idName), row.get(idCol));
                        argSets.add(List.of(GoldenSupport.describeArg(db, table, aliased, idName, idType, idType, v++)));
                    }
                }
                if (argSets != null) {
                    out.put(stdKey, invokeAll(tx, bean, findById, argSets, idType));
                    if (existsById != null) {
                        out.put(iface.getSimpleName() + "#std:existsById(id)",
                                invokeAll(tx, bean, existsById, argSets, idType));
                    }
                }
            }
        }

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("mode", recorded == null ? "record" : "replay");
        root.put("repositories", repos.size());
        root.put("methods", out.size());
        root.put("skipped", skipped);
        root.put("unrecorded", unrecorded);
        root.put("repos", out);
        File target = new File(System.getenv("NIBRAS_GOLDEN_OUT"));
        if (target.getParentFile() != null) target.getParentFile().mkdirs();
        GoldenSupport.JSON.writeValue(target, root);
        System.out.println("[GOLDEN] repositories=" + repos.size() + " methods=" + out.size()
                + " skipped=" + skipped.size() + " unrecorded=" + unrecorded.size() + " -> " + target);
    }

    // ── invocation ─────────────────────────────────────────────────────────

    private Map<String, Object> invokeAll(TransactionTemplate tx, Object bean, Method m,
                                          List<List<Map<String, Object>>> argSets, Class<?>... erasedParamTypes) {
        List<Object> results = new ArrayList<>();
        for (List<Map<String, Object>> descs : argSets) {
            results.add(tx.execute(status -> {
                status.setRollbackOnly();
                Map<String, Object> res = new LinkedHashMap<>();
                try {
                    Object[] args = new Object[descs.size()];
                    Parameter[] ps = m.getParameters();
                    for (int i = 0; i < args.length; i++) {
                        Class<?> type = erasedParamTypes.length > i ? erasedParamTypes[i] : ps[i].getType();
                        args[i] = GoldenSupport.materialise(descs.get(i), type, ps[i].getParameterizedType());
                    }
                    Object value = m.invoke(bean, args);
                    res.put("ok", GoldenSupport.canon(value));
                    Object types = GoldenSupport.typeSignature(value);
                    if (types instanceof List<?>) res.put("types", types);
                } catch (InvocationTargetException e) {
                    res.put("error", describe(e.getTargetException()));
                } catch (Exception e) {
                    res.put("error", describe(e));
                }
                return res;
            }));
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("args", argSets);
        entry.put("results", results);
        return entry;
    }

    @SuppressWarnings("unchecked")
    private static void sortResults(Map<String, Object> entry) {
        for (Object r : (List<Object>) entry.get("results")) {
            if (r instanceof Map<?, ?> m && m.get("ok") instanceof List<?> list) {
                List<Object> sorted = new ArrayList<>(list);
                sorted.sort(Comparator.comparing(String::valueOf));
                ((Map<String, Object>) m).put("ok", sorted);
            }
        }
    }

    private static String describe(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        String msg = String.valueOf(root.getMessage()).replaceAll("\\s+", " ");
        if (System.getenv("NIBRAS_GOLDEN_TRACE") != null) {
            StringBuilder sb = new StringBuilder("[GOLDEN-TRACE] " + root);
            for (int i = 0; i < Math.min(14, root.getStackTrace().length); i++) sb.append("\n    at ").append(root.getStackTrace()[i]);
            System.out.println(sb);
        }
        return root.getClass().getSimpleName() + ": " + (msg.length() > 160 ? msg.substring(0, 160) : msg);
    }

    // ── argument synthesis ─────────────────────────────────────────────────

    private static List<List<Map<String, Object>>> synthesise(Db db, String table, List<Map<String, String>> rows,
                                                              Method m) {
        List<List<Map<String, Object>>> sets = new ArrayList<>();
        int variants = Math.max(1, rows.size());
        if (m.getParameterCount() == 0) variants = 1;
        for (int v = 0; v < variants; v++) {
            Map<String, String> row = rows.isEmpty() ? null : rows.get(v);
            List<Map<String, Object>> descs = new ArrayList<>();
            for (Parameter p : m.getParameters()) {
                Map<String, Object> d = GoldenSupport.describeArg(db, table, row, paramName(p),
                        p.getParameterizedType(), p.getType(), v);
                if ("unsupported".equals(d.get("k"))) return null;
                descs.add(d);
            }
            if (!sets.contains(descs)) sets.add(descs);
        }
        return sets;
    }

    private static String paramName(Parameter p) {
        for (Annotation a : p.getAnnotations()) {
            if (a.annotationType().getSimpleName().equals("Param")) {
                try {
                    return (String) a.annotationType().getMethod("value").invoke(a);
                } catch (ReflectiveOperationException ignored) {
                    // fall back to the compiled name
                }
            }
        }
        return p.getName();
    }

    // ── repository introspection ───────────────────────────────────────────

    private static Class<?> repositoryInterface(Object bean) {
        for (Class<?> c = bean.getClass(); c != null; c = c.getSuperclass()) {
            for (Class<?> i : c.getInterfaces()) {
                if (!Repository.class.isAssignableFrom(i) || !i.getName().startsWith("ak.dev.nibras")) continue;
                if (isOtherStore(i)) return null;
                return i;
            }
        }
        return null;
    }

    private static boolean isOtherStore(Class<?> iface) {
        for (Class<?> parent : allInterfaces(iface)) {
            String n = parent.getName();
            if (n.contains(".cassandra.") || n.contains(".elasticsearch.") || n.contains(".redis.")
                    || n.contains(".reactive.")) {
                return true;
            }
        }
        return false;
    }

    private static List<Class<?>> allInterfaces(Class<?> iface) {
        List<Class<?>> out = new ArrayList<>();
        out.add(iface);
        for (Class<?> p : iface.getInterfaces()) out.addAll(allInterfaces(p));
        return out;
    }

    private static String signature(Method m) {
        return m.getName() + "(" + Arrays.stream(m.getParameterTypes()).map(Class::getSimpleName)
                .collect(Collectors.joining(",")) + ")";
    }

    private static Method find(Class<?> iface, String name, Class<?>... params) {
        try {
            return iface.getMethod(name, params);
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    private static Field idField(Class<?> domain) {
        for (Field f : GoldenSupport.allFields(domain)) {
            for (Annotation a : f.getAnnotations()) {
                String n = a.annotationType().getSimpleName();
                if (n.equals("Id") || n.equals("EmbeddedId")) return f;
            }
        }
        return null;
    }

    private static String idFieldName(Class<?> domain) {
        Field f = idField(domain);
        return f == null ? "id" : f.getName();
    }

    private static String idColumn(Class<?> domain) {
        Field f = idField(domain);
        return f == null || !GoldenSupport.isSimple(f.getType()) ? null : GoldenSupport.columnOf(f);
    }
}
