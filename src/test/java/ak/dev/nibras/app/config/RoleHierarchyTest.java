package ak.dev.nibras.app.config;

import ak.dev.nibras.app.user.enums.Role;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.hierarchicalroles.RoleHierarchy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.Collection;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** Two roles only: ADMIN sits above USER, and no other authority is reachable from either. */
class RoleHierarchyTest {

    private static Set<String> reachable(String role) {
        RoleHierarchy h = SecurityConfig.roleHierarchy();
        Collection<? extends GrantedAuthority> out =
                h.getReachableGrantedAuthorities(java.util.List.of(new SimpleGrantedAuthority(role)));
        return out.stream().map(GrantedAuthority::getAuthority).collect(Collectors.toSet());
    }

    @Test
    void adminReachesAdminAndUserOnly() {
        assertThat(reachable("ROLE_ADMIN")).containsExactlyInAnyOrder("ROLE_ADMIN", "ROLE_USER");
    }

    @Test
    void plainUserReachesOnlyItself() {
        assertThat(reachable("ROLE_USER")).containsExactly("ROLE_USER");
    }

    @Test
    void retiredRolesCarryNoAuthority() {
        for (String retired : new String[]{"ROLE_SCHOLAR", "ROLE_RESEARCHER", "ROLE_MODERATOR", "ROLE_SUPPORT", "ROLE_ANALYST"}) {
            assertThat(reachable(retired)).containsExactly(retired);   // reaches only itself — grants nothing
        }
    }

    @Test
    void theEnumHasExactlyTwoValues() {
        assertThat(Role.values()).containsExactly(Role.USER, Role.ADMIN);
    }
}
