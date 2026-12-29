package ak.dev.nibras.app.moderation.text.config;

import ak.dev.nibras.app.user.entity.User;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The named allow-lists on top of ADMIN (same rules as ReleaseAdmins: an empty list means every ADMIN). */
class TextModRolesTest {

    private static Authentication admin(String name) {
        return new TestingAuthenticationToken(name, "p", "ROLE_ADMIN");
    }

    private static Authentication member(String name) {
        return new TestingAuthenticationToken(name, "p", "ROLE_USER");
    }

    private static Authentication adminUser(String username, String email, UUID id) {
        User u = User.builder().id(id).username(username).email(email).build();
        return new TestingAuthenticationToken(u, "p", "ROLE_ADMIN");
    }

    private static TextModRoles roles(List<String> leads, List<String> childSafety, Map<String, List<String>> reviewers) {
        TextModProperties p = new TextModProperties();
        p.setLeads(leads);
        p.setChildSafetyReviewers(childSafety);
        p.setReviewers(reviewers);
        return new TextModRoles(p);
    }

    @Test
    void withNoListsEveryAdminMayAndAnonymousAndMembersNeverMay() {
        TextModRoles r = roles(List.of(), List.of(), new LinkedHashMap<>());
        Authentication a = admin("anyone");
        assertThat(r.restricted()).isFalse();
        assertThat(r.lead(a)).isTrue();
        assertThat(r.childSafety(a)).isTrue();
        assertThat(r.anyReviewer(a)).isTrue();
        assertThat(r.reviewer(a, "ckb")).isTrue();
        assertThat(r.lead(null)).isFalse();
        assertThat(r.childSafety(null)).isFalse();
        assertThat(r.reviewer(null, "en")).isFalse();
        assertThat(r.lead(member("anyone"))).as("the list is on top of ADMIN, never instead of it").isFalse();
        assertThat(r.childSafety(member("anyone"))).isFalse();
        assertThat(r.reviewer(member("anyone"), "en")).isFalse();
        Authentication notAuthenticated = new TestingAuthenticationToken("x", "p", "ROLE_ADMIN");
        notAuthenticated.setAuthenticated(false);
        assertThat(r.lead(notAuthenticated)).isFalse();
    }

    @Test
    void blanksDoNotMakeAList() {
        TextModRoles r = roles(List.of(" ", ""), List.of(" , ,"), Map.of("ckb", List.of(" ")));
        assertThat(r.restricted()).isFalse();
        assertThat(r.lead(admin("x"))).isTrue();
        assertThat(r.childSafety(admin("x"))).isTrue();
        assertThat(r.reviewer(admin("x"), "ckb")).isTrue();
    }

    @Test
    void aNamedListAllowsOnlyThoseNamesInAnyCaseAndOnlyIfAdmin() {
        TextModRoles r = roles(List.of("Boss", "lead@Nibras.test"), List.of("guardian"), new LinkedHashMap<>());
        assertThat(r.restricted()).isTrue();
        assertThat(r.lead(admin("boss"))).isTrue();
        assertThat(r.lead(admin("BOSS"))).isTrue();
        assertThat(r.lead(admin("someone else"))).isFalse();
        assertThat(r.lead(member("boss"))).as("a listed name that is not an ADMIN gets nothing").isFalse();
        assertThat(r.childSafety(admin("guardian"))).isTrue();
        assertThat(r.childSafety(admin("boss"))).as("a lead is not automatically a child-safety reviewer").isFalse();
        assertThat(r.lead(adminUser("other", "Lead@nibras.test", null))).as("by email").isTrue();
        assertThat(r.lead(adminUser("BOSS", "x@y.test", null))).as("by username of the principal").isTrue();
        UUID id = UUID.randomUUID();
        TextModRoles byId = roles(List.of(id.toString()), List.of(), new LinkedHashMap<>());
        assertThat(byId.lead(adminUser("u", "e@x.test", id))).as("by user id").isTrue();
        assertThat(byId.lead(adminUser("u", "e@x.test", UUID.randomUUID()))).isFalse();
    }

    @Test
    void commaSeparatedTextInOneEntryIsAList() {
        TextModRoles r = roles(List.of("a, b ,C"), List.of(), new LinkedHashMap<>());
        assertThat(r.lead(admin("a"))).isTrue();
        assertThat(r.lead(admin("b"))).isTrue();
        assertThat(r.lead(admin("c"))).isTrue();
        assertThat(r.lead(admin("d"))).isFalse();
    }

    @Test
    void reviewersAreListedPerLanguageAndLeadsMayAlways() {
        Map<String, List<String>> map = new LinkedHashMap<>();
        map.put("ckb", List.of("sora"));
        map.put("ar", List.of("arabi"));
        map.put("*", List.of("everyone"));
        TextModRoles r = roles(List.of("boss"), List.of(), map);
        assertThat(r.reviewer(admin("sora"), "ckb")).isTrue();
        assertThat(r.reviewer(admin("sora"), "ar")).as("a Sorani reviewer does not read Arabic").isFalse();
        assertThat(r.reviewer(admin("sora"), "CKB")).as("language codes are not case sensitive").isTrue();
        assertThat(r.reviewer(admin("arabi"), "ar")).isTrue();
        assertThat(r.reviewer(admin("everyone"), "kmr")).as("the * key is every language").isTrue();
        assertThat(r.reviewer(admin("nobody"), "ckb")).isFalse();
        assertThat(r.reviewer(admin("boss"), "kmr")).as("a lead always may").isTrue();
        assertThat(r.anyReviewer(admin("sora"))).as("no language given: listed anywhere is enough").isTrue();
        assertThat(r.anyReviewer(admin("nobody"))).isFalse();
        assertThat(r.reviewer(member("sora"), "ckb")).isFalse();
        TextModRoles open = roles(List.of("boss"), List.of(), new LinkedHashMap<>());
        assertThat(open.reviewer(admin("anyone"), "ckb")).as("no reviewers at all: every ADMIN, even when leads are named").isTrue();
    }
}
