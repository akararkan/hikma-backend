package ak.dev.nibras.golden;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;

import java.lang.annotation.Annotation;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Proxy;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.Temporal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Shared machinery of the golden-master harness: a persistence-agnostic
 * canonical form for query results (identical for a JPA entity and for the
 * Spring Data JDBC aggregate that replaces it) and deterministic sampling of
 * real argument values from the database.
 *
 * <p>Nothing here depends on JPA or on Spring Data JDBC — annotations are
 * recognised by simple name — so the very same harness runs before and after
 * the migration.</p>
 */
final class GoldenSupport {

    static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private static final Set<String> SKIP_FIELD_ANNOTATIONS =
            Set.of("OneToMany", "ManyToMany", "ElementCollection", "Transient", "MappedCollection");
    private static final int MAX_ITEMS = 200;
    private static final int MAX_DEPTH = 6;

    private GoldenSupport() { }

    // ══════════════════════════════════════════════════════════════════════
    //  Canonical form
    // ══════════════════════════════════════════════════════════════════════

    static Object canon(Object o) {
        return canon(o, 0);
    }

    private static Object canon(Object o, int depth) {
        if (o == null) return null;
        if (depth > MAX_DEPTH) return "<depth>";
        if (o instanceof Optional<?> opt) return canon(opt.orElse(null), depth);
        if (o instanceof Page<?> page) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("total", page.getTotalElements());
            m.put("content", canonIterable(page.getContent(), depth));
            return m;
        }
        if (o instanceof Slice<?> slice) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("hasNext", slice.hasNext());
            m.put("content", canonIterable(slice.getContent(), depth));
            return m;
        }
        Object scalar = scalar(o);
        if (scalar != null) return scalar;
        if (o instanceof Map<?, ?> map) {
            Map<String, Object> m = new TreeMap<>();
            map.forEach((k, v) -> m.put(String.valueOf(scalarOrString(k)), canon(v, depth + 1)));
            return m;
        }
        if (o instanceof Set<?> set) {
            List<Object> items = canonIterable(set, depth);
            items.sort((a, b) -> String.valueOf(a).compareTo(String.valueOf(b)));
            return items;
        }
        if (o instanceof Iterable<?> it) return canonIterable(it, depth);
        if (o.getClass().isArray()) {
            // Object[] projection row: values + a separate type signature
            int n = Array.getLength(o);
            List<Object> vals = new ArrayList<>(n);
            for (int i = 0; i < n; i++) vals.add(canon(Array.get(o, i), depth + 1));
            return vals;
        }
        if (o.getClass().isRecord()) {
            // record projections canonicalise like an Object[] row (component order)
            List<Object> vals = new ArrayList<>();
            for (RecordComponent rc : o.getClass().getRecordComponents()) {
                try {
                    Method acc = rc.getAccessor();
                    acc.setAccessible(true);
                    vals.add(canon(acc.invoke(o), depth + 1));
                } catch (ReflectiveOperationException e) {
                    vals.add("<err>");
                }
            }
            return vals;
        }
        if (Proxy.isProxyClass(o.getClass())) {
            // interface-based projection
            Map<String, Object> m = new TreeMap<>();
            for (Class<?> iface : o.getClass().getInterfaces()) {
                if (iface.getName().startsWith("org.springframework") || iface.getName().startsWith("java.")) continue;
                for (Method g : iface.getMethods()) {
                    if (g.getParameterCount() != 0) continue;
                    String n = g.getName();
                    String key = n.startsWith("get") && n.length() > 3 ? decap(n.substring(3))
                            : n.startsWith("is") && n.length() > 2 ? decap(n.substring(2)) : null;
                    if (key == null) continue;
                    try {
                        m.put(key, canon(g.invoke(o), depth + 1));
                    } catch (ReflectiveOperationException e) {
                        m.put(key, "<err>");
                    }
                }
            }
            return m;
        }
        Object jsonValue = jsonValueOf(o);
        if (jsonValue != null) return canon(jsonValue, depth);
        return canonBean(o, depth);
    }

    /** A value type that serialises as something else ({@code @JsonValue}) is compared as that something. */
    private static Object jsonValueOf(Object o) {
        for (Method m : o.getClass().getMethods()) {
            if (m.getParameterCount() != 0) continue;
            for (Annotation a : m.getAnnotations()) {
                if (a.annotationType().getSimpleName().equals("JsonValue")) {
                    try {
                        return m.invoke(o);
                    } catch (ReflectiveOperationException e) {
                        return null;
                    }
                }
            }
        }
        return null;
    }

    private static List<Object> canonIterable(Iterable<?> it, int depth) {
        List<Object> out = new ArrayList<>();
        int i = 0;
        for (Object e : it) {
            if (i++ >= MAX_ITEMS) {
                out.add("<truncated>");
                break;
            }
            out.add(canon(e, depth + 1));
        }
        return out;
    }

    /** An uninitialised Hibernate proxy has no field values of its own — compare the row behind it. */
    private static Object unproxy(Object o) {
        if (!o.getClass().getName().contains("$HibernateProxy")) return o;
        try {
            Object initializer = o.getClass().getMethod("getHibernateLazyInitializer").invoke(o);
            Method impl = initializer.getClass().getMethod("getImplementation");
            impl.setAccessible(true);
            Object target = impl.invoke(initializer);
            return target != null ? target : o;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return o;
        }
    }

    private static Map<String, Object> canonBean(Object o, int depth) {
        o = unproxy(o);
        Map<String, Object> m = new TreeMap<>();
        Class<?> type = userClass(o.getClass());
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                int mod = f.getModifiers();
                if (Modifier.isStatic(mod) || Modifier.isTransient(mod) || f.isSynthetic()) continue;
                if (f.getName().startsWith("$")) continue;
                if (hasAnyAnnotation(f, SKIP_FIELD_ANNOTATIONS)) continue;
                if (isInverseOneToOne(f)) continue;
                Object v;
                try {
                    f.setAccessible(true);
                    v = f.get(o);
                } catch (Exception e) {
                    continue;
                }
                if (isEntityType(f.getType())) {
                    // to-one association → "<name>Id", exactly the column the JDBC aggregate exposes
                    m.put(f.getName() + "Id", v == null ? null : canon(idOf(v), depth + 1));
                } else if (f.getName().equals("id") && v != null && scalar(v) == null
                        && !(v instanceof Map) && !(v instanceof Iterable) && !v.getClass().isArray()) {
                    // composite key: its parts are compared as plain columns of the row, however the
                    // class models them (@EmbeddedId, @IdClass with several @Id fields, or an embedded @Id)
                    m.putAll(canonBean(v, depth + 1));
                } else {
                    m.put(f.getName(), canon(v, depth + 1));
                }
            }
        }
        return m;
    }

    /** Type signature of a projection row — catches enum-vs-String and Long-vs-BigDecimal drift. */
    static Object typeSignature(Object o) {
        if (o instanceof Optional<?> opt) return typeSignature(opt.orElse(null));
        if (o instanceof Page<?> p) return p.getContent().isEmpty() ? null : typeSignature(p.getContent().get(0));
        if (o instanceof Collection<?> c) return c.isEmpty() ? null : typeSignature(c.iterator().next());
        if (o == null) return null;
        if (o.getClass().isArray() && !(o instanceof byte[])) {
            List<String> sig = new ArrayList<>();
            for (int i = 0; i < Array.getLength(o); i++) sig.add(typeName(Array.get(o, i)));
            return sig;
        }
        if (o.getClass().isRecord()) {
            List<String> sig = new ArrayList<>();
            for (RecordComponent rc : o.getClass().getRecordComponents()) {
                try {
                    Method acc = rc.getAccessor();
                    acc.setAccessible(true);
                    sig.add(typeName(acc.invoke(o)));
                } catch (ReflectiveOperationException e) {
                    sig.add("?");
                }
            }
            return sig;
        }
        return typeName(o);
    }

    private static String typeName(Object v) {
        if (v == null) return "null";
        if (v instanceof Timestamp) return "LocalDateTime";
        if (v instanceof Enum<?> e) return e.getDeclaringClass().getSimpleName();
        return userClass(v.getClass()).getSimpleName();
    }

    private static Object scalarOrString(Object o) {
        Object s = scalar(o);
        return s != null ? s : String.valueOf(o);
    }

    /** Canonical string of a scalar, or {@code null} when {@code o} is not a scalar. */
    static Object scalar(Object o) {
        if (o instanceof String s) return s;
        if (o instanceof Boolean b) return b;
        if (o instanceof UUID u) return u.toString();
        if (o instanceof Enum<?> e) return e.name();
        if (o instanceof Character c) return c.toString();
        if (o instanceof BigInteger || o instanceof Long || o instanceof Integer || o instanceof Short
                || o instanceof Byte) {
            return o.toString();
        }
        if (o instanceof java.util.concurrent.atomic.AtomicLong al) return String.valueOf(al.get());
        if (o instanceof Number n) {
            BigDecimal bd = o instanceof BigDecimal b ? b : BigDecimal.valueOf(n.doubleValue());
            return bd.setScale(6, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
        }
        if (o instanceof Timestamp ts) return ts.toLocalDateTime().toString();
        if (o instanceof java.sql.Date d) return d.toLocalDate().toString();
        if (o instanceof java.util.Date d) return Instant.ofEpochMilli(d.getTime()).toString();
        if (o instanceof Temporal t) return t.toString();
        if (o instanceof java.time.Duration d) return d.toString();
        if (o instanceof byte[] bytes) return "bytes:" + bytes.length;
        if (o instanceof Class<?> c) return c.getName();
        if (o.getClass().getName().equals("org.postgresql.util.PGobject")) return String.valueOf(o);
        return null;
    }

    // ══════════════════════════════════════════════════════════════════════
    //  Persistence-agnostic reflection helpers
    // ══════════════════════════════════════════════════════════════════════

    static Class<?> userClass(Class<?> c) {
        while (c != null && (c.getName().contains("$HibernateProxy") || c.getName().contains("$$"))) {
            c = c.getSuperclass();
        }
        return c;
    }

    static boolean isEntityType(Class<?> c) {
        if (c == null || c.isPrimitive() || c.isEnum() || c.getName().startsWith("java.")) return false;
        c = userClass(c);
        for (Annotation a : c.getAnnotations()) {
            String n = a.annotationType().getSimpleName();
            if (n.equals("Entity") || n.equals("Table")) return true;
        }
        return false;
    }

    private static boolean hasAnyAnnotation(Field f, Set<String> simpleNames) {
        for (Annotation a : f.getAnnotations()) {
            if (simpleNames.contains(a.annotationType().getSimpleName())) return true;
        }
        return false;
    }

    private static boolean isInverseOneToOne(Field f) {
        for (Annotation a : f.getAnnotations()) {
            if (a.annotationType().getSimpleName().equals("OneToOne")) {
                try {
                    Object mappedBy = a.annotationType().getMethod("mappedBy").invoke(a);
                    return mappedBy instanceof String s && !s.isEmpty();
                } catch (ReflectiveOperationException e) {
                    return false;
                }
            }
        }
        return false;
    }

    static Object idOf(Object entity) {
        try {
            Method m = entity.getClass().getMethod("getId");
            return m.invoke(entity);
        } catch (ReflectiveOperationException e) {
            return "<no-id>";
        }
    }

    /** Table name of a domain type, whether it is declared with JPA's or Spring Data Relational's {@code @Table}. */
    static String tableOf(Class<?> domainType) {
        for (Class<?> c = domainType; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Annotation a : c.getAnnotations()) {
                if (!a.annotationType().getSimpleName().equals("Table")) continue;
                for (String attr : new String[]{"name", "value"}) {
                    try {
                        Object v = a.annotationType().getMethod(attr).invoke(a);
                        if (v instanceof String s && !s.isBlank()) return s;
                    } catch (ReflectiveOperationException ignored) {
                        // try the next attribute
                    }
                }
            }
        }
        return snake(domainType.getSimpleName());
    }

    static String snake(String camel) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < camel.length(); i++) {
            char ch = camel.charAt(i);
            if (Character.isUpperCase(ch)) {
                if (i > 0 && camel.charAt(i - 1) != '_') sb.append('_');
                sb.append(Character.toLowerCase(ch));
            } else if (ch == '-') {
                sb.append('_');
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    private static String decap(String s) {
        return Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }

    // ══════════════════════════════════════════════════════════════════════
    //  Database sampling
    // ══════════════════════════════════════════════════════════════════════

    static final class Db {
        final JdbcTemplate jdbc;
        /** table → ordered column names */
        final Map<String, List<String>> columns = new TreeMap<>();
        private final Map<String, List<Map<String, String>>> rowCache = new LinkedHashMap<>();
        private final Map<String, List<String>> poolCache = new LinkedHashMap<>();

        Db(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
            jdbc.query("select table_name, column_name from information_schema.columns "
                    + "where table_schema = 'public' order by table_name, ordinal_position", rs -> {
                columns.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(rs.getString(2));
            });
        }

        boolean hasTable(String t) {
            return columns.containsKey(t);
        }

        /** Up to three deterministic sample rows of a table, every value rendered as a string. */
        List<Map<String, String>> sampleRows(String table) {
            if (!hasTable(table)) return List.of();
            return rowCache.computeIfAbsent(table, t -> jdbc.query(
                    "select * from \"" + t + "\" t order by md5(t::text) limit 3", (rs, i) -> {
                        Map<String, String> row = new LinkedHashMap<>();
                        var md = rs.getMetaData();
                        for (int c = 1; c <= md.getColumnCount(); c++) {
                            row.put(md.getColumnName(c), render(rs.getObject(c)));
                        }
                        return row;
                    }));
        }

        /** Up to three distinct values of a column name, looked up in {@code preferredTable} first, then anywhere. */
        List<String> pool(String preferredTable, String column) {
            String key = preferredTable + "/" + column;
            return poolCache.computeIfAbsent(key, k -> {
                List<String> tables = new ArrayList<>();
                if (preferredTable != null && columns.getOrDefault(preferredTable, List.of()).contains(column)) {
                    tables.add(preferredTable);
                }
                columns.forEach((t, cols) -> {
                    if (cols.contains(column) && !tables.contains(t)) tables.add(t);
                });
                for (String t : tables) {
                    List<String> vals = values(t, column);
                    if (!vals.isEmpty()) return vals;
                }
                return List.of();
            });
        }

        List<String> values(String table, String column) {
            if (!columns.getOrDefault(table, List.of()).contains(column)) return List.of();
            return jdbc.query("select v from (select distinct \"" + column + "\"::text as v from \"" + table
                    + "\" where \"" + column + "\" is not null) s order by md5(v) limit 3",
                    (rs, i) -> rs.getString(1));
        }

        private static String render(Object v) {
            if (v == null) return null;
            if (v instanceof Timestamp ts) return ts.toLocalDateTime().toString();
            if (v instanceof java.sql.Date d) return d.toLocalDate().toString();
            if (v instanceof java.sql.Array) return null;
            return String.valueOf(v);
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    //  Argument synthesis (string form) and materialisation (typed form)
    // ══════════════════════════════════════════════════════════════════════

    static final String FAR_PAST = "2000-01-01T00:00:00";
    static final String FAR_FUTURE = "2100-01-01T00:00:00";
    static final String FIXED_NOW = "2026-12-17T12:00:00";

    /**
     * Serialisable description of one argument: {@code {"k":"null"}}, {@code {"k":"s","v":"…"}},
     * {@code {"k":"list","v":[…]}}, {@code {"k":"page","p":0,"s":5}} or {@code {"k":"obj","v":{field:value}}}.
     */
    static Map<String, Object> describeArg(Db db, String table, Map<String, String> row, String name, Type genericType,
                                           Class<?> type, int variant) {
        Map<String, Object> d = new LinkedHashMap<>();
        if (Pageable.class.isAssignableFrom(type)) {
            d.put("k", "page");
            d.put("p", 0);
            d.put("s", 5);
            return d;
        }
        if (Sort.class.isAssignableFrom(type)) {
            d.put("k", "sort");
            return d;
        }
        if (Collection.class.isAssignableFrom(type) || (type.isArray() && type != byte[].class)) {
            Class<?> elem = type.isArray() ? type.getComponentType() : elementType(genericType);
            String col = snake(singular(name));
            List<String> vals = new ArrayList<>();
            if (col.equals("id") || name.equals("ids")) vals.addAll(db.values(table, "id"));
            if (vals.isEmpty()) vals.addAll(db.values(table, col));
            if (vals.isEmpty()) vals.addAll(db.pool(table, col));
            vals.removeIf(v -> !parses(elem, v));
            if (vals.isEmpty()) {
                String fb = fallback(db, table, singular(name), elem, variant);
                if (fb != null) vals.add(fb);
            }
            d.put("k", "list");
            d.put("v", vals);
            return d;
        }
        if (isSimple(type)) {
            String col = snake(name);
            String v = row != null && row.containsKey(col) ? row.get(col) : null;
            if (v == null || !parses(type, v)) v = fallback(db, table, name, type, variant);
            if (v == null) {
                d.put("k", "null");
            } else {
                d.put("k", "s");
                d.put("v", v);
            }
            return d;
        }
        // composite-id / embeddable value object: fill its fields from the sample row
        Map<String, Object> fields = new LinkedHashMap<>();
        for (Field f : allFields(type)) {
            if (Modifier.isStatic(f.getModifiers()) || !isSimple(f.getType())) continue;
            String col = columnOf(f);
            String v = row != null ? row.get(col) : null;
            if (v == null || !parses(f.getType(), v)) v = fallback(db, table, f.getName(), f.getType(), variant);
            fields.put(f.getName(), v);
        }
        if (fields.isEmpty()) {
            d.put("k", "unsupported");
            d.put("t", type.getName());
            return d;
        }
        d.put("k", "obj");
        d.put("v", fields);
        return d;
    }

    private static String fallback(Db db, String table, String name, Class<?> type, int variant) {
        String n = name.toLowerCase();
        if (type == UUID.class) {
            List<String> pool = db.pool(table, snake(name));
            if (pool.isEmpty()) pool = db.values("users", "id");
            return pool.isEmpty() ? "00000000-0000-0000-0000-000000000001" : pool.get(variant % pool.size());
        }
        if (type == String.class) {
            if (n.matches(".*(pattern|query|term|prefix|search|keyword|like|needle|text).*") || n.equals("q")) {
                return "a";
            }
            List<String> pool = db.pool(table, snake(name));
            return pool.isEmpty() ? "x" : pool.get(variant % pool.size());
        }
        if (type.isEnum()) {
            Object[] cs = type.getEnumConstants();
            return ((Enum<?>) cs[variant % cs.length]).name();
        }
        if (type == boolean.class || type == Boolean.class) return variant % 2 == 0 ? "false" : "true";
        if (type == LocalDateTime.class || type == Instant.class || type == OffsetDateTime.class
                || type == java.util.Date.class) {
            if (n.matches(".*(since|after|from|start|newer).*")) return FAR_PAST;
            if (n.matches(".*(before|until|cutoff|threshold|older|expir|end|to)$")
                    || n.matches(".*(before|until|cutoff|threshold|older).*")) {
                return FAR_FUTURE;
            }
            return FIXED_NOW;
        }
        if (type == LocalDate.class) return n.matches(".*(since|after|from|start).*") ? "2000-01-01" : "2026-12-17";
        if (Number.class.isAssignableFrom(type) || type.isPrimitive()) {
            if (n.matches(".*(limit|size|max|top|count|take).*") || n.equals("n")) return "5";
            if (n.matches(".*(offset|page|skip).*")) return "0";
            if (n.matches(".*(days|hours|minutes|seconds|window).*")) return "30";
            return "1";
        }
        return null;
    }

    static Object materialise(Map<String, Object> d, Class<?> type, Type genericType) {
        String k = String.valueOf(d.get("k"));
        switch (k) {
            case "null":
                return null;
            case "page":
                return PageRequest.of(((Number) d.get("p")).intValue(), ((Number) d.get("s")).intValue());
            case "sort":
                return Sort.unsorted();
            case "s":
                return parse(type, (String) d.get("v"));
            case "list": {
                if (type.isArray()) {
                    List<?> raw = (List<?>) d.get("v");
                    Object arr = Array.newInstance(type.getComponentType(), raw.size());
                    for (int i = 0; i < raw.size(); i++) {
                        Array.set(arr, i, parse(type.getComponentType(), String.valueOf(raw.get(i))));
                    }
                    return arr;
                }
                Class<?> elem = elementType(genericType);
                Collection<Object> out = Set.class.isAssignableFrom(type) ? new LinkedHashSet<>() : new ArrayList<>();
                for (Object v : (List<?>) d.get("v")) out.add(parse(elem, String.valueOf(v)));
                return out;
            }
            case "obj": {
                try {
                    var ctor = type.getDeclaredConstructor();
                    ctor.setAccessible(true);
                    Object o = ctor.newInstance();
                    Map<?, ?> fields = (Map<?, ?>) d.get("v");
                    for (Field f : allFields(type)) {
                        if (!fields.containsKey(f.getName())) continue;
                        Object raw = fields.get(f.getName());
                        f.setAccessible(true);
                        f.set(o, raw == null ? null : parse(f.getType(), String.valueOf(raw)));
                    }
                    return o;
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException("cannot build " + type.getName(), e);
                }
            }
            default:
                throw new UnsupportedOperationException("unsupported argument type " + d.get("t"));
        }
    }

    private static boolean parses(Class<?> type, String v) {
        try {
            parse(type, v);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    static Object parse(Class<?> type, String v) {
        if (v == null) return null;
        if (type == String.class || type == Object.class) return v;
        if (type == UUID.class) return UUID.fromString(v);
        if (type == long.class || type == Long.class) return new BigDecimal(v).longValue();
        if (type == int.class || type == Integer.class) return new BigDecimal(v).intValue();
        if (type == short.class || type == Short.class) return new BigDecimal(v).shortValue();
        if (type == double.class || type == Double.class) return Double.parseDouble(v);
        if (type == float.class || type == Float.class) return Float.parseFloat(v);
        if (type == BigDecimal.class) return new BigDecimal(v);
        if (type == boolean.class || type == Boolean.class) {
            if (v.equals("t")) return true;
            if (v.equals("f")) return false;
            return Boolean.parseBoolean(v);
        }
        if (type.isEnum()) return Enum.valueOf((Class<Enum>) type, v);
        if (type == LocalDateTime.class) return LocalDateTime.parse(v.replace(' ', 'T'));
        if (type == LocalDate.class) return LocalDate.parse(v.length() > 10 ? v.substring(0, 10) : v);
        if (type == Instant.class) return LocalDateTime.parse(v.replace(' ', 'T')).toInstant(ZoneOffset.UTC);
        if (type == OffsetDateTime.class) return LocalDateTime.parse(v.replace(' ', 'T')).atOffset(ZoneOffset.UTC);
        if (type == java.util.Date.class) {
            return java.util.Date.from(LocalDateTime.parse(v.replace(' ', 'T')).toInstant(ZoneOffset.UTC));
        }
        throw new IllegalArgumentException("no parser for " + type.getName());
    }

    static boolean isSimple(Class<?> t) {
        return t.isPrimitive() || t.isEnum() || t == String.class || t == UUID.class
                || Number.class.isAssignableFrom(t) || t == Boolean.class || Temporal.class.isAssignableFrom(t)
                || t == java.util.Date.class || t == Object.class;
    }

    static Class<?> elementType(Type generic) {
        if (generic instanceof ParameterizedType pt && pt.getActualTypeArguments().length == 1) {
            Type a = pt.getActualTypeArguments()[0];
            if (a instanceof Class<?> c) return c;
            if (a instanceof java.lang.reflect.WildcardType w && w.getUpperBounds()[0] instanceof Class<?> c) return c;
        }
        return String.class;
    }

    static List<Field> allFields(Class<?> type) {
        List<Field> out = new ArrayList<>();
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (!f.isSynthetic()) out.add(f);
            }
        }
        return out;
    }

    /** Column of a field: the {@code name}/{@code value} of whichever {@code @Column} it carries, else snake_case. */
    static String columnOf(Field f) {
        for (Annotation a : f.getAnnotations()) {
            if (!a.annotationType().getSimpleName().equals("Column")) continue;
            for (String attr : new String[]{"name", "value"}) {
                try {
                    Object v = a.annotationType().getMethod(attr).invoke(a);
                    if (v instanceof String s && !s.isBlank()) return s;
                } catch (ReflectiveOperationException ignored) {
                    // next attribute
                }
            }
        }
        return snake(f.getName());
    }

    static String singular(String name) {
        if (name.endsWith("Ids")) return name.substring(0, name.length() - 1);
        if (name.equals("ids")) return "id";
        if (name.endsWith("ies")) return name.substring(0, name.length() - 3) + "y";
        if (name.endsWith("ses")) return name.substring(0, name.length() - 2);
        if (name.endsWith("s")) return name.substring(0, name.length() - 1);
        return name;
    }
}
