package ak.dev.nibras.app.common.security;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Best-effort architectural guard (no new dependency — it scans the sources). It keeps two promises of the RBAC
 * policy from silently eroding:
 *
 * <ol>
 *   <li><b>No retired role is referenced.</b> SCHOLAR / RESEARCHER / MODERATOR / SUPPORT / ANALYST must not appear as a
 *       role anywhere in main code (only the role enum's own history, the tolerant converter and the policy docs).</li>
 *   <li><b>ADMIN never gets an edit shortcut.</b> {@code Role.ADMIN}, {@code ROLE_ADMIN} and {@code isAdmin(} may appear
 *       only in files that were reviewed and are about MODERATION or ACCOUNT management (the allowlist below). A new file
 *       using them in a content service fails this test, which forces a review: use
 *       {@link ContentAccessPolicy} (author-only edit) and an admin controller for takedowns instead.</li>
 * </ol>
 */
class RbacPolicyScanTest {

    private static final Path MAIN = Paths.get("src/main/java");

    /** Files that may mention ADMIN as a role — each reviewed: moderation, account management, auth plumbing or read-only. */
    private static final Set<String> ADMIN_ALLOWED_PREFIXES = Set.of(
            "ak/dev/nibras/app/admin/",                          // the admin plane: moderation + operations (ADMIN-only controllers)
            "ak/dev/nibras/app/appupdate/",                      // app version policy: ADMIN-only admin routes (named release admins on top); no content is touched
            "ak/dev/nibras/app/user/enums/Role.java",
            "ak/dev/nibras/app/user/entity/User.java",
            "ak/dev/nibras/app/user/controller/AdminUserController.java",
            "ak/dev/nibras/app/user/service/impl/AdminUserServiceImpl.java",   // role grants, last-admin protection (account management)
            "ak/dev/nibras/app/common/security/ContentAccessPolicy.java",
            "ak/dev/nibras/app/config/SecurityConfig.java",
            "ak/dev/nibras/app/settings/safety/sanction/",       // sanctioning accounts = account management
            "ak/dev/nibras/app/moderation/",                     // the moderation workflow: decisions by ADMIN with audit
            "ak/dev/nibras/app/media/",                          // staff may VIEW an original for moderation; take down with a reason
            "ak/dev/nibras/app/post/cassandra/controller/CassandraFeedController.java",   // READ of a non-published post (appeal UX)
            "ak/dev/nibras/app/post/cassandra/controller/CassandraSoundController.java",  // deprecated upload: ADMIN auto-approve of ITS OWN sound
            "ak/dev/nibras/app/feed/",                           // admin feed/reels operations; viewer capability flags
            "ak/dev/nibras/app/search/",                         // admin search operations
            "ak/dev/nibras/app/common/search/",                  // admin search operations
            "ak/dev/nibras/app/common/tag/",                     // admin tag operations
            "ak/dev/nibras/app/knowledge/",                      // admin taxonomy operations
            "ak/dev/nibras/app/audit/",                          // audit log viewing
            "ak/dev/nibras/app/chat/",                           // admin chat OPERATIONS (take down a file, stop shares); not message editing
            "ak/dev/nibras/app/create/",                         // admin ops on publish jobs
            "ak/dev/nibras/app/security/",                       // jwt / impersonation plumbing
            "ak/dev/nibras/app/jobs/",                           // scheduled jobs notifying admins
            "ak/dev/nibras/app/common/messages/",                // message constants
            "ak/dev/nibras/app/user/repository/",                // queries (countByRole, findActiveByRoles(ADMIN) for alerts)
            "ak/dev/nibras/app/privacy/"                         // admin erasure operations
    );

    private static final Pattern RETIRED = Pattern.compile(
            "Role\\.(SCHOLAR|RESEARCHER|MODERATOR|SUPPORT|ANALYST)\\b|ROLE_(SCHOLAR|RESEARCHER|MODERATOR|SUPPORT|ANALYST)\\b"
                    + "|hasAnyRole\\([^)]*'(SCHOLAR|RESEARCHER|MODERATOR|SUPPORT|ANALYST)'"
                    + "|hasRole\\('(SCHOLAR|RESEARCHER|MODERATOR|SUPPORT|ANALYST)'\\)");
    private static final Pattern ADMIN_USE = Pattern.compile("Role\\.ADMIN\\b|ROLE_ADMIN\\b|\\bisAdmin\\s*\\(|hasRole\\('ADMIN'\\)");
    private static final Set<String> RETIRED_ALLOWED = Set.of(
            "ak/dev/nibras/app/user/enums/Role.java",
            "ak/dev/nibras/app/common/jdbc/RoleConverters.java");

    @Test
    void noRetiredRoleIsReferencedInMainCode() throws IOException {
        List<String> hits = new ArrayList<>();
        for (Path p : javaFiles()) {
            String rel = rel(p);
            if (RETIRED_ALLOWED.contains(rel)) continue;
            String src = code(p);
            if (RETIRED.matcher(src).find()) hits.add(rel);
        }
        assertThat(hits).as("these files still reference a retired role (SCHOLAR/RESEARCHER/MODERATOR/SUPPORT/ANALYST)").isEmpty();
    }

    @Test
    void adminIsOnlyReferencedWhereItIsAboutModerationOrAccountManagement() throws IOException {
        List<String> offenders = new ArrayList<>();
        for (Path p : javaFiles()) {
            String rel = rel(p);
            if (ADMIN_ALLOWED_PREFIXES.stream().anyMatch(rel::startsWith)) continue;
            String src = code(p);
            if (ADMIN_USE.matcher(src).find()) offenders.add(rel);
        }
        assertThat(offenders)
                .as("an ADMIN role check appeared outside the reviewed moderation/account files — content EDIT must be author-only "
                        + "(ContentAccessPolicy). If this is moderation or account management, add the file to the allowlist in this test "
                        + "and document it in docs/security/RBAC.md")
                .isEmpty();
    }

    @Test
    void noServiceLetsAnAdminEditByBypassingOwnership() throws IOException {
        // The two historical bypass shapes: "owner || admin" in a can-manage helper, and a role-widened @PreAuthorize on a content controller.
        Pattern ownerOrAdmin = Pattern.compile("getId\\(\\)\\.equals\\([^)]*\\)\\s*\\|\\|\\s*[a-zA-Z.()]*getRole\\(\\)\\s*==\\s*Role\\.ADMIN");
        List<String> offenders = new ArrayList<>();
        for (Path p : javaFiles()) {
            String src = code(p);
            if (ownerOrAdmin.matcher(src).find()) offenders.add(rel(p));
        }
        assertThat(offenders).as("owner-or-admin shortcuts are forbidden").isEmpty();
    }

    @Test
    void contentAccessPolicyIsUsedByTheServicesThatChangeContent() throws IOException {
        for (String file : List.of(
                "ak/dev/nibras/app/qna/service/impl/QuestionServiceImpl.java")) {
            assertThat(Files.readString(MAIN.resolve(file), StandardCharsets.UTF_8))
                    .as(file + " must route edits through ContentAccessPolicy").contains("ContentAccessPolicy");
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────

    private static List<Path> javaFiles() throws IOException {
        try (Stream<Path> s = Files.walk(MAIN)) {
            return s.filter(p -> p.toString().endsWith(".java")).toList();
        }
    }

    private static final Pattern BLOCK_COMMENT = Pattern.compile("/\\*.*?\\*/", Pattern.DOTALL);
    private static final Pattern LINE_COMMENT = Pattern.compile("(?m)^\\s*//.*$|(?<=[;{}])\\s*//.*$");

    /** The file's source without comments, so prose that merely mentions a role name is not a violation. */
    private static String code(Path p) throws IOException {
        String src = Files.readString(p, StandardCharsets.UTF_8);
        src = BLOCK_COMMENT.matcher(src).replaceAll(" ");
        return LINE_COMMENT.matcher(src).replaceAll(" ");
    }

    private static String rel(Path p) {
        return MAIN.relativize(p).toString().replace('\\', '/');
    }
}
