package ak.dev.nibras.app.guest.routes;

import ak.dev.nibras.app.guest.rules.OpenRoutes;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Route inventory (docs/guest/BRIEF.md AC5), the build-time guard of "deny by default". It reads the REAL controller mappings (reflection over every
 * {@code @Controller}) and compares them with {@code src/test/resources/guest/routes.csv}:
 * <ol>
 *   <li>every controller route has a row in the table, and every row is a real route (adding a route without a row fails the build);</li>
 *   <li>the routes the table calls PUBLIC are exactly {@link OpenRoutes#ALL}, the explicit allow-list (an open route must be added there on purpose);</li>
 *   <li>every WRITE route (POST, PUT, PATCH, DELETE) that is not on that list has a guard: a {@code @PreAuthorize} that is not permitAll, an
 *       admin path (ADMIN at the chain level), or an inline 401 in the handler (the source of the handler is scanned).</li>
 * </ol>
 * HTTP-level proof that guarded writes answer 401 without a token is {@code RbacHttpTest} (needs the database, not part of this fast check) and the
 * live check in docs/guest/API.md.
 */
class GuestRouteInventoryTest {

    private static final Path MAIN = Paths.get("src/main/java");
    private static final Path CSV = Paths.get("src/test/resources/guest/routes.csv");
    private static final Set<String> WRITES = Set.of("POST", "PUT", "PATCH", "DELETE");

    record Row(String method, String path, String controller, String auth) {
        String key() { return method + " " + norm(path); }
    }

    // ───────────── the three promises ─────────────

    @Test
    void everyControllerRouteIsInTheTableAndEveryRowIsARealRoute() throws Exception {
        Set<String> code = codeRoutes().keySet();
        Set<String> table = new TreeSet<>();
        for (Row r : csv()) table.add(r.key());
        Set<String> missing = new TreeSet<>(code);
        missing.removeAll(table);
        Set<String> stale = new TreeSet<>(table);
        stale.removeAll(code);
        assertThat(missing).as("controller routes with NO row in src/test/resources/guest/routes.csv: add a row (method,path,controller,auth,gated_action) "
                + "and decide whether the route is open (then also add it to OpenRoutes)").isEmpty();
        assertThat(stale).as("rows of routes.csv that no controller serves (remove or fix them)").isEmpty();
    }

    @Test
    void theOpenListIsExactlyTheExplicitAllowList() throws Exception {
        Set<String> open = new TreeSet<>();
        for (Row r : csv()) if (r.auth().startsWith("PUBLIC")) open.add(r.key());
        Set<String> allow = new TreeSet<>(OpenRoutes.ALL);
        Set<String> extra = new TreeSet<>(open);
        extra.removeAll(allow);
        Set<String> gone = new TreeSet<>(allow);
        gone.removeAll(open);
        assertThat(extra).as("routes the table calls PUBLIC that are not in OpenRoutes.ALL (open on purpose? add them there and say why)").isEmpty();
        assertThat(gone).as("routes in OpenRoutes.ALL that the table does not call PUBLIC").isEmpty();
    }

    @Test
    void everyWriteRouteThatIsNotOpenHasAGuard() throws Exception {
        Map<String, Method> code = codeRoutes();
        List<String> unguarded = new ArrayList<>();
        int checked = 0;
        for (Row r : csv()) {
            if (!WRITES.contains(r.method()) || OpenRoutes.ALL.contains(r.key())) continue;
            Method m = code.get(r.key());
            if (m == null) continue;                                         // reported by the first test
            checked++;
            if (!guarded(r, m)) unguarded.add(r.key() + "  (" + r.controller() + ")");
        }
        assertThat(checked).as("sanity: the scan must look at the write routes").isGreaterThan(300);
        assertThat(unguarded).as("write routes with no visible 401 guard (add @PreAuthorize(\"isAuthenticated()\") or an explicit check)").isEmpty();
    }

    @Test
    void openWriteRoutesAreTheReviewedOnes() {
        // Each open WRITE route is listed with the reason it may stay open. A new open write route must be reviewed and added here.
        Set<String> openWrites = new TreeSet<>();
        for (String k : OpenRoutes.ALL) if (WRITES.contains(k.substring(0, k.indexOf(' ')))) openWrites.add(k);
        assertThat(openWrites).containsExactlyInAnyOrderElementsOf(OpenRoutes.REVIEWED_OPEN_WRITES.keySet());
        OpenRoutes.REVIEWED_OPEN_WRITES.values().forEach(why -> assertThat(why).isNotBlank());
    }

    // ───────────── guard detection ─────────────

    private static final Pattern INLINE_GUARD = Pattern.compile(
            "requireCurrentUserId|requireCurrentUser|SecurityUtils\\.|UnauthorizedException|HttpStatus\\.UNAUTHORIZED|status\\(401\\)|AUTH_REQUIRED|requireUser\\(|"
                    + "getCurrentUserId|currentUserId\\(|requireViewer|requireMe|requireAuth|authenticated\\(|isAuthenticated|"
                    + "\\brequire\\w*\\(|\\bviewer\\(|\\bneed\\(|\\bowner\\(|\\bme\\(|\\buid\\(|\\w+\\.getId\\(\\)|\\bcurrent\\w*\\(");

    private static boolean guarded(Row r, Method m) throws IOException {
        if (r.path().startsWith("/api/v1/admin/")) return true;                // SecurityConfig: ADMIN at the chain level
        PreAuthorize pa = AnnotatedElementUtils.findMergedAnnotation(m, PreAuthorize.class);
        if (pa == null) pa = AnnotatedElementUtils.findMergedAnnotation(m.getDeclaringClass(), PreAuthorize.class);
        if (pa != null && !pa.value().contains("permitAll")) return true;
        return handlerSourceHasGuard(m);
    }

    /** The handler's source (from its declaration to the next mapping annotation or 80 lines) mentions an authentication check. */
    private static boolean handlerSourceHasGuard(Method m) throws IOException {
        Path file = MAIN.resolve(m.getDeclaringClass().getName().replace('.', '/') + ".java");
        if (!Files.exists(file)) {
            Class<?> top = m.getDeclaringClass();
            while (top.getEnclosingClass() != null) top = top.getEnclosingClass();
            file = MAIN.resolve(top.getName().replace('.', '/') + ".java");
        }
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        Pattern decl = Pattern.compile("\\b" + Pattern.quote(m.getName()) + "\\s*\\(");
        for (int i = 0; i < lines.size(); i++) {
            if (!decl.matcher(lines.get(i)).find() || !lines.get(i).matches("^\\s*(public|protected|private|[A-Za-z<].*)\\s+\\w+.*") ) continue;
            if (lines.get(i).contains("=") && !lines.get(i).contains("(")) continue;
            StringBuilder sb = new StringBuilder();
            for (int j = i; j < Math.min(lines.size(), i + 80); j++) {
                if (j > i + 3 && lines.get(j).matches("^\\s*@(Get|Post|Put|Patch|Delete|Request)Mapping.*")) break;
                sb.append(lines.get(j)).append('\n');
            }
            if (INLINE_GUARD.matcher(sb).find()) return true;
        }
        return false;
    }

    // ───────────── reading the code and the table ─────────────

    private static Map<String, Method> codeRoutes() throws Exception {
        ClassPathScanningCandidateComponentProvider p = new ClassPathScanningCandidateComponentProvider(false);
        p.addIncludeFilter(new AnnotationTypeFilter(Controller.class));
        Map<String, Method> out = new TreeMap<>();
        for (BeanDefinition bd : p.findCandidateComponents("ak.dev.nibras.app")) {
            Class<?> c = Class.forName(bd.getBeanClassName());
            RequestMapping base = AnnotatedElementUtils.findMergedAnnotation(c, RequestMapping.class);
            String[] bases = base == null || base.path().length == 0 ? new String[]{""} : base.path();
            for (Method m : c.getMethods()) {
                RequestMapping rm = AnnotatedElementUtils.findMergedAnnotation(m, RequestMapping.class);
                if (rm == null) continue;
                String[] paths = rm.path().length == 0 ? new String[]{""} : rm.path();
                List<String> methods = new ArrayList<>();
                for (RequestMethod rmeth : rm.method()) methods.add(rmeth.name());
                if (methods.isEmpty()) methods.add("ANY");
                for (String b : bases) for (String pa : paths) for (String me : methods) out.put(me + " " + norm(join(b, pa)), m);
            }
        }
        return out;
    }

    private static String join(String a, String b) {
        String s = (a.startsWith("/") || a.isEmpty() ? a : "/" + a) + (b.isEmpty() || b.startsWith("/") ? b : "/" + b);
        return s.isEmpty() ? "/" : s;
    }

    /** Variable names and their patterns do not matter: {id}, {postId}, {file:[a-z]{6}} are all {}. */
    static String norm(String path) {
        StringBuilder sb = new StringBuilder();
        int depth = 0;
        for (char ch : path.toCharArray()) {
            if (ch == '{') { if (depth++ == 0) sb.append("{}"); }
            else if (ch == '}') depth--;
            else if (depth == 0) sb.append(ch);
        }
        return sb.toString();
    }

    private static List<Row> csv() throws IOException {
        List<Row> out = new ArrayList<>();
        List<String> lines = Files.readAllLines(CSV, StandardCharsets.UTF_8);
        for (int i = 1; i < lines.size(); i++) {
            if (lines.get(i).isBlank()) continue;
            List<String> f = fields(lines.get(i));
            out.add(new Row(f.get(0), f.get(1), f.get(2), f.get(3)));
        }
        return out;
    }

    private static List<String> fields(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean q = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == '"') q = !q;
            else if (ch == ',' && !q) { out.add(cur.toString()); cur.setLength(0); }
            else cur.append(ch);
        }
        out.add(cur.toString());
        return out;
    }

    @SuppressWarnings("unused")
    private static List<String> asList(String... s) { return Arrays.asList(s); }
}
