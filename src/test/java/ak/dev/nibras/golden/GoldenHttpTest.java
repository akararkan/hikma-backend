package ak.dev.nibras.golden;

import ak.dev.nibras.golden.GoldenSupport.Db;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ValueConstants;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.io.File;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * Golden master of the read side of the HTTP API: every GET endpoint is called
 * through the real MVC stack (security, services, mappers, serialisation) as a
 * real user and as an admin, and status + JSON body are written to
 * {@code NIBRAS_GOLDEN_HTTP_OUT}. With {@code NIBRAS_GOLDEN_HTTP_ARGS} the
 * recorded request list is replayed instead of being derived again.
 *
 * <p>Must only ever point at a disposable copy of a database.</p>
 */
@EnabledIfEnvironmentVariable(named = "NIBRAS_GOLDEN_DB_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "NIBRAS_GOLDEN_HTTP_OUT", matches = ".+")
@SpringBootTest
@AutoConfigureMockMvc
@org.springframework.context.annotation.Import(SqlCounter.class)
class GoldenHttpTest {

    private static final Set<String> VOLATILE = Set.of("timestamp", "traceId", "serverTime", "generatedAt", "now",
            "asOf", "lastRunAt", "uptime", "checkedAt", "computedAt", "fetchedAt", "requestId", "expiresIn");
    private static final Pattern VAR = Pattern.compile("\\{(\\w+)(?::[^}]*)?}");

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> System.getenv("NIBRAS_GOLDEN_DB_URL"));
        r.add("spring.data.redis.database", () -> "7");
        // this context must not consume from the shared RabbitMQ queues
        r.add("spring.rabbitmq.listener.simple.auto-startup", () -> "false");
        r.add("spring.rabbitmq.listener.direct.auto-startup", () -> "false");
    }

    @MockitoBean(name = "taskScheduler")
    ThreadPoolTaskScheduler scheduler;

    /** Replaying hundreds of GETs must not write request-audit rows into the shared dev Cassandra. */
    @MockitoBean
    ak.dev.nibras.app.audit.service.AuditLogService auditLogService;

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserDetailsService userDetailsService;
    @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mapping;

    private Db db;
    private String principalId;

    @Test
    @SuppressWarnings("unchecked")
    void recordOrReplay() throws Exception {
        db = new Db(jdbc);
        String userEmail = jdbc.queryForObject("""
                select u.email from users u left join user_follows f on f.follower_id = u.id
                where u.is_enabled and u.deleted_at is null and u.role <> 'ADMIN'
                group by u.id, u.email order by count(f.follower_id) desc, u.id limit 1""", String.class);
        String adminEmail = jdbc.queryForObject("""
                select email from users where role = 'ADMIN' and is_enabled and deleted_at is null
                order by id limit 1""", String.class);

        principalId = jdbc.queryForObject("select id::text from users where email = ?", String.class, userEmail);

        List<Map<String, String>> requests;
        String argsFile = System.getenv("NIBRAS_GOLDEN_HTTP_ARGS");
        if (argsFile != null && !argsFile.isBlank()) {
            Map<String, Object> root = GoldenSupport.JSON.readValue(new File(argsFile), new TypeReference<>() { });
            requests = (List<Map<String, String>>) root.get("requests");
        } else {
            requests = deriveRequests();
        }

        Map<String, Object> responses = new LinkedHashMap<>();
        Map<Integer, Integer> statusHistogram = new TreeMap<>();
        for (Map<String, String> req : requests) {
            String url = req.get("url");
            boolean admin = "admin".equals(req.get("as"));
            // a fresh principal per request, exactly like the JWT filter does
            UserDetails principal = userDetailsService.loadUserByUsername(admin ? adminEmail : userEmail);
            Map<String, Object> res = new LinkedHashMap<>();
            try {
                MockHttpServletRequestBuilder rb = get(java.net.URI.create(url)).with(user(principal))
                        .accept(MediaType.APPLICATION_JSON);
                MvcResult result = mvc.perform(rb).andReturn();
                int status = result.getResponse().getStatus();
                statusHistogram.merge(status, 1, Integer::sum);
                res.put("status", status);
                res.put("body", body(result.getResponse().getContentAsString(StandardCharsets.UTF_8)));
            } catch (Throwable t) {
                Throwable root = t;
                while (root.getCause() != null && root.getCause() != root) root = root.getCause();
                statusHistogram.merge(-1, 1, Integer::sum);
                res.put("status", -1);
                res.put("body", root.getClass().getSimpleName());
            }
            responses.put(req.get("as") + " " + url, res);
        }

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("user", userEmail);
        root.put("admin", adminEmail);
        root.put("statusHistogram", statusHistogram);
        root.put("requests", requests);
        root.put("responses", responses);
        File target = new File(System.getenv("NIBRAS_GOLDEN_HTTP_OUT"));
        if (target.getParentFile() != null) target.getParentFile().mkdirs();
        GoldenSupport.JSON.writeValue(target, root);
        System.out.println("[GOLDEN-HTTP] requests=" + requests.size() + " statuses=" + statusHistogram + " -> " + target);

        // Optional timing: the same requests again, N passes, wall time per pass.
        String passes = System.getenv("NIBRAS_GOLDEN_HTTP_TIMING_PASSES");
        int n = passes == null || passes.isBlank() ? 0 : Integer.parseInt(passes.trim());
        // With NIBRAS_GOLDEN_HTTP_SQL_OUT set, the last pass also writes the SQL each request sent.
        String sqlOut = System.getenv("NIBRAS_GOLDEN_HTTP_SQL_OUT");
        Map<String, List<String>> sqlByRequest = new LinkedHashMap<>();
        for (int pass = 1; pass <= n; pass++) {
            boolean traced = pass == n && sqlOut != null && !sqlOut.isBlank();
            long statementsBefore = SqlCounter.STATEMENTS.get();
            Map<Integer, Integer> warmStatuses = new TreeMap<>();
            long started = System.nanoTime();
            for (Map<String, String> req : requests) {
                boolean admin = "admin".equals(req.get("as"));
                if (traced) SqlCounter.startTrace();
                UserDetails principal = userDetailsService.loadUserByUsername(admin ? adminEmail : userEmail);
                try {
                    int status = mvc.perform(get(java.net.URI.create(req.get("url"))).with(user(principal))
                            .accept(MediaType.APPLICATION_JSON)).andReturn().getResponse().getStatus();
                    warmStatuses.merge(status, 1, Integer::sum);
                } catch (Throwable failed) {
                    warmStatuses.merge(-1, 1, Integer::sum);
                }
                if (traced) sqlByRequest.put(req.get("as") + " " + req.get("url"), SqlCounter.stopTrace());
            }
            if (traced) GoldenSupport.JSON.writeValue(new File(sqlOut), sqlByRequest);
            long ms = (System.nanoTime() - started) / 1_000_000;
            long statements = SqlCounter.STATEMENTS.get() - statementsBefore;
            System.out.println("[GOLDEN-HTTP-TIMING] pass=" + pass + " requests=" + requests.size()
                    + " ms=" + ms + " sqlStatements=" + statements + " statuses=" + warmStatuses
                    + (warmStatuses.equals(statusHistogram) ? "" : "  <-- differs from the first (cold-cache) pass"));
        }
    }


    // ── response canonicalisation ──────────────────────────────────────────

    private static Object body(String raw) {
        if (raw == null || raw.isBlank()) return "";
        try {
            JsonNode tree = GoldenSupport.JSON.readTree(raw);
            return mask(tree);
        } catch (Exception notJson) {
            return raw.length() > 300 ? raw.substring(0, 300) : raw;
        }
    }

    private static JsonNode mask(JsonNode n) {
        if (n instanceof ObjectNode o) {
            List<String> names = new ArrayList<>();
            o.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                if (VOLATILE.contains(name)) o.put(name, "<masked>");
                else o.set(name, mask(o.get(name)));
            }
            return o;
        }
        if (n instanceof ArrayNode a) {
            for (int i = 0; i < a.size(); i++) a.set(i, mask(a.get(i)));
            return a;
        }
        if (n instanceof TextNode t && t.asText().contains("X-Amz-")) {
            String s = t.asText();
            return new TextNode(s.substring(0, s.indexOf('?')) + "?<presigned>");
        }
        return n;
    }

    // ── request derivation ─────────────────────────────────────────────────

    private List<Map<String, String>> deriveRequests() {
        Map<String, Map<String, String>> out = new TreeMap<>();
        for (Map.Entry<RequestMappingInfo, HandlerMethod> e : mapping.getHandlerMethods().entrySet()) {
            RequestMappingInfo info = e.getKey();
            HandlerMethod hm = e.getValue();
            if (!info.getMethodsCondition().getMethods().contains(RequestMethod.GET)) continue;
            if (info.getProducesCondition().getProducibleMediaTypes().stream()
                    .anyMatch(mt -> mt.includes(MediaType.TEXT_EVENT_STREAM) && !mt.isWildcardType())) {
                continue;
            }
            String returnType = hm.getMethod().getReturnType().getSimpleName();
            if (returnType.contains("Emitter") || returnType.contains("Streaming")) continue;

            for (String pattern : info.getPatternValues()) {
                if (pattern.startsWith("/actuator") || pattern.contains("/stream") || pattern.contains("/sse")
                        || pattern.equals("/error") || pattern.startsWith("/ws") || pattern.contains("/export")
                        || pattern.contains("**")) {
                    continue;
                }
                String as = pattern.contains("/admin/") ? "admin" : "user";
                int variants = VAR.matcher(pattern).find() ? 2 : 1;
                for (int v = 0; v < variants; v++) {
                    String url = buildUrl(pattern, hm, v);
                    if (url == null) continue;
                    Map<String, String> req = new LinkedHashMap<>();
                    req.put("as", as);
                    req.put("url", url);
                    out.put(as + " " + url, req);
                }
            }
        }
        return new ArrayList<>(out.values());
    }

    private String buildUrl(String pattern, HandlerMethod hm, int variant) {
        Map<String, Class<?>> pathTypes = new LinkedHashMap<>();
        StringBuilder query = new StringBuilder();
        DefaultParameterNameDiscoverer names = new DefaultParameterNameDiscoverer();
        for (MethodParameter p : hm.getMethodParameters()) {
            p.initParameterNameDiscovery(names);
            PathVariable pv = p.getParameterAnnotation(PathVariable.class);
            if (pv != null) {
                String n = !pv.name().isEmpty() ? pv.name() : !pv.value().isEmpty() ? pv.value() : p.getParameterName();
                pathTypes.put(n, p.getParameterType());
            }
            RequestParam rp = p.getParameterAnnotation(RequestParam.class);
            if (rp != null && rp.required() && ValueConstants.DEFAULT_NONE.equals(rp.defaultValue())
                    && p.getParameterType() != Optional.class) {
                String n = !rp.name().isEmpty() ? rp.name() : !rp.value().isEmpty() ? rp.value() : p.getParameterName();
                String val = paramValue(pattern, n, p.getParameterType(), variant);
                if (val == null) return null;
                query.append(query.length() == 0 ? '?' : '&').append(n).append('=')
                        .append(URLEncoder.encode(val, StandardCharsets.UTF_8));
            }
        }
        Matcher m = VAR.matcher(pattern);
        StringBuilder url = new StringBuilder();
        while (m.find()) {
            String name = m.group(1);
            Class<?> type = pathTypes.getOrDefault(name, guessType(name));
            String val = pathValue(pattern.substring(0, m.start()), name, type, variant);
            m.appendReplacement(url, Matcher.quoteReplacement(URLEncoder.encode(val, StandardCharsets.UTF_8)));
        }
        m.appendTail(url);
        return url + query.toString();
    }

    private static Class<?> guessType(String name) {
        return name.equals("id") || name.endsWith("Id") ? UUID.class : String.class;
    }

    private String paramValue(String pattern, String name, Class<?> type, int variant) {
        if (type == UUID.class) return pathValue(pattern, name, type, variant);
        if (type == String.class) {
            String n = name.toLowerCase();
            if (n.equals("q") || n.matches(".*(query|term|prefix|search|keyword|text).*")) return "a";
            List<String> pool = db.pool(null, GoldenSupport.snake(name));
            return pool.isEmpty() ? "a" : pool.get(variant % pool.size());
        }
        if (type.isEnum()) return ((Enum<?>) type.getEnumConstants()[0]).name();
        if (type == boolean.class || type == Boolean.class) return "false";
        if (Number.class.isAssignableFrom(type) || type.isPrimitive()) return "1";
        if (type.getSimpleName().equals("LocalDateTime")) return GoldenSupport.FAR_PAST;
        if (type.getSimpleName().equals("LocalDate")) return "2000-01-01";
        if (java.util.Collection.class.isAssignableFrom(type)) return pathValue(pattern, GoldenSupport.singular(name), UUID.class, variant);
        return null;
    }

    private static final Map<String, String[]> NAMED = Map.ofEntries(
            Map.entry("username", new String[]{"users", "username"}),
            Map.entry("handle", new String[]{"users", "username"}),
            Map.entry("researchId", new String[]{"researches", "id"}),
            Map.entry("questionId", new String[]{"questions", "id"}),
            Map.entry("answerId", new String[]{"question_answers", "id"}),
            Map.entry("conversationId", new String[]{"conversations", "id"}),
            Map.entry("mediaId", new String[]{"media_assets", "id"}),
            Map.entry("assetId", new String[]{"media_assets", "id"}),
            Map.entry("topicId", new String[]{"topics", "id"}),
            Map.entry("madhhabId", new String[]{"madhhabs", "id"}),
            Map.entry("reportId", new String[]{"reports", "id"}),
            Map.entry("caseId", new String[]{"moderation_cases", "id"}),
            Map.entry("ircId", new String[]{"researches", "irc_id"}),
            Map.entry("shareToken", new String[]{"researches", "share_token"}));

    private static final Map<String, String> SEGMENT_TABLE = Map.ofEntries(
            Map.entry("media", "media_assets"), Map.entry("research", "researches"),
            Map.entry("answers", "question_answers"), Map.entry("comments", "research_comments"),
            Map.entry("profiles", "user_profiles"), Map.entry("profile", "users"), Map.entry("me", "users"),
            Map.entry("sessions", "refresh_tokens"), Map.entry("keywords", "platform_keywords"),
            Map.entry("announcements", "platform_announcements"), Map.entry("cases", "moderation_cases"),
            Map.entry("requests", "message_requests"), Map.entry("scholars", "users"),
            Map.entry("researchers", "users"), Map.entry("members", "users"), Map.entry("followers", "users"),
            Map.entry("following", "users"), Map.entry("qna", "questions"));

    private String pathValue(String prefix, String name, Class<?> type, int variant) {
        List<String> vals = List.of();
        String[] named = NAMED.get(name);
        if (name.equals("conversationId") || (name.equals("id") && prefix.endsWith("/conversations/"))) {
            // conversations the calling user actually belongs to, so the member-only endpoints answer 200
            vals = jdbc.query("select conversation_id::text from conversation_members where user_id = ?::uuid "
                    + "order by md5(conversation_id::text) limit 3", (rs, i) -> rs.getString(1), principalId);
        }
        if (!vals.isEmpty()) {
            // resolved above
        } else if (named != null) {
            vals = db.values(named[0], named[1]);
        } else if (name.matches("(?i)(.*user.*id|targetId|followerId|followingId|authorId|memberId|scholarId|peerId"
                + "|otherId|blockedId|mutedId|recipientId|ownerId|actorId|adminId|researcherId|participantId)")) {
            vals = db.values("users", "id");
        } else if (name.endsWith("Id") && name.length() > 2) {
            String table = tableFor(name.substring(0, name.length() - 2));
            if (table != null) vals = db.values(table, "id");
        } else if (name.equals("id")) {
            String[] segs = prefix.split("/");
            for (int i = segs.length - 1; i >= 0 && vals.isEmpty(); i--) {
                if (segs[i].isEmpty() || segs[i].startsWith("{")) continue;
                String table = tableFor(segs[i]);
                if (table != null) vals = db.values(table, "id");
            }
        }
        if (vals.isEmpty()) vals = db.pool(null, GoldenSupport.snake(name));
        if (vals.isEmpty() && type == UUID.class) vals = db.values("users", "id");
        String v = vals.isEmpty() ? "x" : vals.get(variant % vals.size());
        if (type == UUID.class && !v.matches("[0-9a-fA-F-]{36}")) v = "00000000-0000-0000-0000-000000000001";
        if ((Number.class.isAssignableFrom(type) || type == long.class || type == int.class) && !v.matches("-?\\d+")) {
            v = "1";
        }
        return v;
    }

    private String tableFor(String word) {
        String w = GoldenSupport.snake(word);
        if (SEGMENT_TABLE.containsKey(w)) return SEGMENT_TABLE.get(w);
        List<String> candidates = new ArrayList<>(List.of(w, w + "s", w + "es"));
        if (w.endsWith("y")) candidates.add(w.substring(0, w.length() - 1) + "ies");
        if (w.endsWith("s")) candidates.add(w.substring(0, w.length() - 1));
        for (String c : candidates) {
            if (db.hasTable(c) && db.columns.get(c).contains("id")) return c;
        }
        String best = null;
        for (String c : candidates) {
            for (String t : db.columns.keySet()) {
                if (t.endsWith("_" + c) && db.columns.get(t).contains("id") && (best == null || t.length() < best.length())) {
                    best = t;
                }
            }
        }
        return best;
    }
}
