package ak.dev.nibras.app.config;

import org.junit.jupiter.api.Test;
import org.springframework.security.access.hierarchicalroles.RoleHierarchy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.Collection;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class RoleHierarchyTest {

    private static Set<String> reachable(String role) {
        RoleHierarchy h = SecurityConfig.roleHierarchy();
        Collection<? extends GrantedAuthority> out =
                h.getReachableGrantedAuthorities(java.util.List.of(new SimpleGrantedAuthority(role)));
        return out.stream().map(GrantedAuthority::getAuthority).collect(Collectors.toSet());
    }

    @Test
    void adminReachesEveryStaffAndContentRole() {
        assertThat(reachable("ROLE_ADMIN")).containsExactlyInAnyOrder(
                "ROLE_ADMIN", "ROLE_MODERATOR", "ROLE_SUPPORT", "ROLE_ANALYST",
                "ROLE_SCHOLAR", "ROLE_RESEARCHER", "ROLE_USER");
    }

    @Test
    void scholarInheritsResearcherAndUser() {
        assertThat(reachable("ROLE_SCHOLAR"))
                .containsExactlyInAnyOrder("ROLE_SCHOLAR", "ROLE_RESEARCHER", "ROLE_USER");
    }

    @Test
    void staffRolesInheritUserButNotEachOther() {
        for (String staff : new String[]{"ROLE_MODERATOR", "ROLE_SUPPORT", "ROLE_ANALYST"}) {
            assertThat(reachable(staff)).containsExactlyInAnyOrder(staff, "ROLE_USER");
        }
    }

    @Test
    void plainUserReachesOnlyItself() {
        assertThat(reachable("ROLE_USER")).containsExactly("ROLE_USER");
    }
}
