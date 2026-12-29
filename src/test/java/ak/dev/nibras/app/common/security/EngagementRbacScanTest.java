package ak.dev.nibras.app.common.security;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.lang.reflect.RecordComponent;
import java.util.*;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Structural guard for docs/security/RBAC.md §9 "Engagement": an ADMIN is an ordinary user for likes, reactions, saves,
 * shares, votes, polls, comments and views — they act AS THEMSELVES, and a counter can never be written through an
 * endpoint. The check reads the REAL controller mappings (no Spring context, no database), so a new route that breaks
 * the rule fails CI the day it is added:
 *
 * <ol>
 *   <li><b>Member engagement routes name no actor.</b> A route whose path or handler is an engagement verb may not accept a
 *       {@code userId}/{@code actorId}/{@code authorId}… parameter or body field — the actor is always the authenticated
 *       principal, so nobody (an admin included) can like, save, vote or comment "as" somebody else.</li>
 *   <li><b>No endpoint writes a counter.</b> No request parameter or body field anywhere (member OR admin plane) is named
 *       like a counter ({@code likeCount}, {@code viewCount}, {@code saveCount}…).</li>
 *   <li><b>The admin plane has no engagement verbs.</b> A mutating {@code /admin/**} route whose path is an engagement verb
 *       must be one of the reviewed takedowns below, and every one of those must demand a {@code reason}.</li>
 * </ol>
 */
class EngagementRbacScanTest {

    /** A path segment / handler name that is an engagement verb. */
    private static final Pattern ENGAGEMENT = Pattern.compile(
            "(?i)(^|[/{}_-])(likes?|reactions?|react|saves?|saved|shares?|reposts?|votes?|polls?|comments?|replies|reply|views?|reanswer|answers?|bookmarks?|pin)($|[/{}_-])");

    /** Parameter / field names that would let the caller choose WHO acts. */
    private static final Set<String> ACTOR = Set.of("userid", "actorid", "authorid", "ownerid", "onbehalfof", "asuser", "byuser",
            "reactorid", "voterid", "viewerid", "commenterid", "saverid", "sharerid");

    /** Names that would let a caller write a number the system owns. */
    private static final Set<String> COUNTER = Set.of("likecount", "likescount", "viewcount", "viewscount", "reactioncount", "reactionscount",
            "savecount", "savescount", "sharecount", "sharescount", "commentcount", "commentscount", "answercount", "answerscount",
            "votecount", "votescount", "replycount", "repliescount", "playcount", "watchcount", "downloadcount", "counters", "counter");

    /**
     * Admin routes that touch an engagement noun on purpose — each is a MODERATION TAKEDOWN or a read-only/triage action, not
     * a way to engage. Reviewed 2026-12-21. A new entry needs the same review (and a mandatory reason: see test 3).
     * Key = HTTP method + " " + path pattern; value = why it is safe.
     */
    private static final Map<String, String> ADMIN_ENGAGEMENT_ALLOWED = Map.ofEntries(
            Map.entry("DELETE /api/v1/admin/content/comments/{commentId}", "TAKEDOWN: a comment, reason + snapshot + audit"),
            Map.entry("DELETE /api/v1/admin/qna/answers/{answerId}", "TAKEDOWN: an answer/reply, reason + moderation record + audit"),
            Map.entry("POST /api/v1/admin/search/answers/reindex", "OPERATION: rebuilds the answer search index; changes no content or counter"));

    /** The allowlisted routes that are operations on an index, not takedowns of someone's content — they need no reason. */
    private static final Set<String> NO_REASON_NEEDED = Set.of("POST /api/v1/admin/search/answers/reindex");

    /** Member routes that name another user on purpose (the target, not the actor). */
    private static final Set<String> TARGET_USER_ALLOWED = Set.of(
            "POST /api/v1/users/me/follow-requests/{requesterId}/approve",
            "POST /api/v1/users/me/follow-requests/{requesterId}/decline");

    private record Route(String method, String path, Method handler, Class<?> controller) {
        String key() { return method + " " + path; }
    }

    private static List<Route> routes() throws ClassNotFoundException {
        ClassPathScanningCandidateComponentProvider scan = new ClassPathScanningCandidateComponentProvider(false);
        scan.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        scan.addIncludeFilter(new AnnotationTypeFilter(Controller.class));
        List<Route> out = new ArrayList<>();
        for (BeanDefinition bd : scan.findCandidateComponents("ak.dev.nibras")) {
            Class<?> c = Class.forName(bd.getBeanClassName());
            RequestMapping base = AnnotatedElementUtils.findMergedAnnotation(c, RequestMapping.class);
            List<String> prefixes = base == null || base.path().length == 0 ? List.of("") : List.of(base.path());
            for (Method m : c.getDeclaredMethods()) {
                if (!Modifier.isPublic(m.getModifiers()) || m.isSynthetic()) continue;
                RequestMapping rm = AnnotatedElementUtils.findMergedAnnotation(m, RequestMapping.class);
                if (rm == null) continue;
                List<String> own = rm.path().length == 0 ? List.of("") : List.of(rm.path());
                for (var verb : rm.method()) {
                    String http = verb.name();
                    if (!Set.of("POST", "PUT", "PATCH", "DELETE").contains(http)) continue;
                    for (String p : prefixes) for (String q : own) out.add(new Route(http, join(p, q), m, c));
                }
            }
        }
        return out;
    }

    private static String join(String a, String b) {
        String s = (a + "/" + b).replaceAll("/{2,}", "/");
        return s.length() > 1 && s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    /** Names the caller can set: query/path/form parameters and the fields of the body type (one level, records and beans). */
    private static Map<String, String> inputs(Method m) {
        Map<String, String> names = new LinkedHashMap<>();
        for (Parameter p : m.getParameters()) {
            RequestParam rp = p.getAnnotation(RequestParam.class);
            PathVariable pv = p.getAnnotation(PathVariable.class);
            RequestBody rb = p.getAnnotation(RequestBody.class);
            ModelAttribute ma = p.getAnnotation(ModelAttribute.class);
            if (rp != null) names.put(first(rp.name(), rp.value(), p.getName()), "param");
            else if (pv != null) names.put(first(pv.name(), pv.value(), p.getName()), "path");
            else if (rb != null || ma != null) for (String f : fields(p.getType())) names.put(f, "body " + p.getType().getSimpleName());
        }
        return names;
    }

    private static String first(String a, String b, String fallback) { return !a.isEmpty() ? a : !b.isEmpty() ? b : fallback; }

    private static Set<String> fields(Class<?> type) {
        Set<String> out = new LinkedHashSet<>();
        if (type.isRecord()) for (RecordComponent rc : type.getRecordComponents()) out.add(rc.getName());
        else if (!type.getName().startsWith("java.") && !type.isPrimitive() && !type.isEnum())
            for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass())
                for (var f : c.getDeclaredFields()) if (!f.isSynthetic() && !Modifier.isStatic(f.getModifiers())) out.add(f.getName());
        return out;
    }

    private static boolean engagement(Route r) {
        return ENGAGEMENT.matcher(r.path()).find() || ENGAGEMENT.matcher(r.handler().getName()).find();
    }

    // ── 1 ─────────────────────────────────────────────────────────────────────

    @Test
    void memberEngagementRoutesNeverLetTheCallerNameTheActor() throws Exception {
        List<String> bad = new ArrayList<>();
        int checked = 0;
        for (Route r : routes()) {
            if (r.path().contains("/admin/") || !engagement(r)) continue;
            checked++;
            if (TARGET_USER_ALLOWED.contains(r.key())) continue;
            inputs(r.handler()).forEach((n, where) -> {
                if (ACTOR.contains(n.toLowerCase(Locale.ROOT))) bad.add(r.key() + " accepts '" + n + "' (" + where + ") in " + r.controller().getSimpleName() + "#" + r.handler().getName());
            });
        }
        assertThat(checked).as("engagement routes found").isGreaterThan(40);
        assertThat(bad).as("an engagement route must act as the authenticated user, never as a caller-chosen one").isEmpty();
    }

    // ── 2 ─────────────────────────────────────────────────────────────────────

    @Test
    void noEndpointCanWriteACounter() throws Exception {
        List<String> bad = new ArrayList<>();
        for (Route r : routes())
            inputs(r.handler()).forEach((n, where) -> {
                if (COUNTER.contains(n.toLowerCase(Locale.ROOT))) bad.add(r.key() + " accepts '" + n + "' (" + where + ") in " + r.controller().getSimpleName());
            });
        assertThat(bad).as("counters are derived by the system and may not be set through any endpoint").isEmpty();
    }

    // ── 3 ─────────────────────────────────────────────────────────────────────

    @Test
    void theAdminPlaneHasNoEngagementVerbsOnlyReviewedTakedownsThatDemandAReason() throws Exception {
        List<String> bad = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Route r : routes()) {
            if (!r.path().contains("/admin/") || !engagement(r)) continue;
            seen.add(r.key());
            if (!ADMIN_ENGAGEMENT_ALLOWED.containsKey(r.key())) {
                bad.add("UNREVIEWED admin engagement route: " + r.key() + " (" + r.controller().getSimpleName() + "#" + r.handler().getName() + ")");
                continue;
            }
            if (NO_REASON_NEEDED.contains(r.key())) continue;
            boolean demandsReason = inputs(r.handler()).keySet().stream().anyMatch(n -> n.equalsIgnoreCase("reason"))
                    || Arrays.stream(r.handler().getParameters()).anyMatch(p -> p.getName().equalsIgnoreCase("reason"));
            if (!demandsReason) bad.add("allowed admin takedown without a reason input: " + r.key());
        }
        assertThat(bad).isEmpty();
        assertThat(ADMIN_ENGAGEMENT_ALLOWED.keySet()).as("stale allowlist entries (route no longer exists)").isSubsetOf(seen);
    }
}
