package ak.dev.nibras.app.common.security;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Source-scanning guard (same style as {@link RbacPolicyScanTest}, no new dependency): a handler that is reachable without
 * a token and returns {@code UserResponse} must never be able to put the e-mail, role or e-mail verification of a member
 * into the answer for an anonymous caller. The only place a {@code UserResponse} is built is {@code UserMapper}, and it
 * fills those fields only behind the viewer decision.
 */
class UserResponseExposureScanTest {

    private static final Path MAIN = Paths.get("src/main/java");
    private static final Pattern HANDLER = Pattern.compile(
            "@(Get|Post|Put|Patch|Delete)Mapping\\s*(\\([^)]*\\))?((?:(?!@(?:Get|Post|Put|Patch|Delete)Mapping)[\\s\\S])*?)\\b(?:public\\s+)?ResponseEntity<(?:Page<|List<)?UserResponse>*\\s+(\\w+)\\s*\\(");

    @Test void userResponseIsOnlyBuiltByTheViewerAwareMapper() throws IOException {
        List<String> offenders = new ArrayList<>();
        for (Path p : javaFiles()) {
            String rel = rel(p);
            if (rel.equals("ak/dev/nibras/app/user/mapper/UserMapper.java") || rel.equals("ak/dev/nibras/app/user/dto/response/UserResponse.java")) continue;
            if (code(p).contains("new UserResponse(")) offenders.add(rel);
        }
        assertThat(offenders).as("only UserMapper may construct a UserResponse (it decides what each viewer sees)").isEmpty();
    }

    @Test void theMapperFillsEmailRoleAndVerificationOnlyBehindTheViewerDecision() throws IOException {
        String src = code(MAIN.resolve("ak/dev/nibras/app/user/mapper/UserMapper.java"));
        assertThat(src).contains("includeAccountFields ? u.getEmail() : null")
                .contains("includeAccountFields ? u.getRole() : null")
                .contains("includeAccountFields ? Boolean.valueOf(u.isEmailVerified()) : null");
        assertThat(count(src, "getEmail()")).as("the mapper must read the e-mail in exactly one place").isEqualTo(1);
        assertThat(count(src, "getRole()")).as("the mapper must read the role in exactly one place").isEqualTo(1);
        // every non-self view is built through seesPrivateFieldsOf (self or ADMIN)
        assertThat(src).contains("viewer.seesPrivateFieldsOf(");
        // the unprivileged default overloads delegate to the viewer of the request (anonymous in a background thread)
        assertThat(src).contains("return toResponse(u, ProfileViewer.current());");
    }

    @Test void theResponseRecordAllowsTheThreePrivateFieldsToBeAbsent() throws IOException {
        String src = code(MAIN.resolve("ak/dev/nibras/app/user/dto/response/UserResponse.java"));
        assertThat(src).contains("Boolean         isEmailVerified");       // boxed: null = absent for strangers
        assertThat(src).contains("withoutPrivateFields()").contains("asPrivateCard()");
    }

    @Test void everyUnauthenticatedUserResponseHandlerReadsThroughTheViewerAwareServices() throws IOException {
        List<String> checked = new ArrayList<>();
        List<String> offenders = new ArrayList<>();
        for (Path p : javaFiles()) {
            String rel = rel(p);
            if (!rel.contains("/controller/") && !rel.endsWith("Controller.java")) continue;
            String src = code(p);
            Matcher m = HANDLER.matcher(src);
            while (m.find()) {
                String between = m.group(3);
                String name = m.group(4);
                String before = src.substring(Math.max(0, src.lastIndexOf('}', m.start())), m.start());   // annotations written above the mapping
                boolean authenticated = between.contains("@PreAuthorize") || before.contains("@PreAuthorize");
                if (authenticated) continue;
                String body = body(src, m.end());
                checked.add(rel + "#" + name);
                // a public handler may only delegate to a service call, never touch the entity or mapper itself
                if (body.contains("getEmail()") || body.contains("userMapper") || body.contains("UserRepository")) offenders.add(rel + "#" + name);
            }
        }
        assertThat(checked).as("the scan must actually see the public user handlers").contains(
                "ak/dev/nibras/app/user/controller/UserController.java#getById",
                "ak/dev/nibras/app/user/controller/UserController.java#getByUsername",
                "ak/dev/nibras/app/user/controller/UserController.java#search",
                "ak/dev/nibras/app/user/controller/UserSocialController.java#getFollowers",
                "ak/dev/nibras/app/user/controller/UserProfileController.java#getPublicProfile");
        assertThat(offenders).as("public UserResponse handlers must not build or read account fields themselves").isEmpty();
    }

    @Test void theEmailLookupIsNeverAnonymous() throws IOException {
        String src = code(MAIN.resolve("ak/dev/nibras/app/user/controller/UserController.java"));
        int at = src.indexOf("@GetMapping(\"/email/{email}\")");
        assertThat(at).isGreaterThan(-1);
        String head = src.substring(at, src.indexOf("getByEmail", at));
        assertThat(head).contains("@PreAuthorize(\"isAuthenticated()\")");
        assertThat(body(src, src.indexOf("getByEmail", at))).contains("rateLimiter.check(");
    }

    @Test void thePublicProfileCacheHoldsOnlyTheStrangerView() throws IOException {
        String src = code(MAIN.resolve("ak/dev/nibras/app/user/service/impl/PublicProfileReader.java"));
        assertThat(src).contains("userMapper.toPublicBase(user)");
        String svc = code(MAIN.resolve("ak/dev/nibras/app/user/service/impl/UserProfileServiceImpl.java"));
        assertThat(svc).as("the profile service must not cache a viewer-specific response").doesNotContain("@Cacheable");
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private static int count(String s, String needle) {
        int n = 0;
        for (int i = s.indexOf(needle); i >= 0; i = s.indexOf(needle, i + needle.length())) n++;
        return n;
    }

    /** The text of the method body that starts after {@code from} (brace matching). */
    private static String body(String src, int from) {
        int open = src.indexOf('{', from);
        int depth = 0;
        for (int i = open; i < src.length(); i++) {
            char ch = src.charAt(i);
            if (ch == '{') depth++;
            else if (ch == '}' && --depth == 0) return src.substring(open, i + 1);
        }
        return src.substring(open);
    }

    private static List<Path> javaFiles() throws IOException {
        try (Stream<Path> s = Files.walk(MAIN)) {
            return s.filter(p -> p.toString().endsWith(".java")).toList();
        }
    }

    private static String rel(Path p) { return MAIN.relativize(p).toString().replace('\\', '/'); }

    /** Source without comments, so a mention in documentation never counts. */
    private static String code(Path p) throws IOException {
        return Files.readString(p, StandardCharsets.UTF_8).replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
    }
}
