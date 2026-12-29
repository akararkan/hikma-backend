package ak.dev.nibras.app.common.security;

import ak.dev.nibras.app.common.jdbc.RoleConverters;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.enums.Role;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Two roles only, and anything old reads as least privilege (USER) — never a crash and never a promotion. */
class RoleTest {

    @ParameterizedTest @ValueSource(strings = {"SCHOLAR", "RESEARCHER", "MODERATOR", "SUPPORT", "ANALYST", "SUPER_ADMIN", "garbage", "", "ROLE_SCHOLAR", "ROLE_MODERATOR"})
    void retiredAndUnknownRolesReadAsUser(String raw) {
        assertThat(Role.fromLegacy(raw)).isEqualTo(Role.USER);
        assertThat(new RoleConverters().convert(raw)).isEqualTo(Role.USER);
    }

    @ParameterizedTest @ValueSource(strings = {"ADMIN", "admin", " Admin ", "ROLE_ADMIN"})
    void adminReadsAsAdmin(String raw) {
        assertThat(Role.fromLegacy(raw)).isEqualTo(Role.ADMIN);
    }

    @Test void nullAndUserReadAsUser() {
        assertThat(Role.fromLegacy(null)).isEqualTo(Role.USER);
        assertThat(Role.fromLegacy("USER")).isEqualTo(Role.USER);
    }

    @Test void jsonCarryingAnOldRoleDeserializesAsUser() throws Exception {
        ObjectMapper m = new ObjectMapper();
        assertThat(m.readValue("\"SCHOLAR\"", Role.class)).isEqualTo(Role.USER);
        assertThat(m.readValue("\"ADMIN\"", Role.class)).isEqualTo(Role.ADMIN);
    }

    @Test void adminInputIsStrict_onlyUserOrAdmin() {
        assertThat(Role.parseStrict("user")).isEqualTo(Role.USER);
        assertThat(Role.parseStrict("ADMIN")).isEqualTo(Role.ADMIN);
        for (String bad : new String[]{"SCHOLAR", "RESEARCHER", "MODERATOR", "SUPPORT", "ANALYST", "", "root", null}) {
            assertThrows(IllegalArgumentException.class, () -> Role.parseStrict(bad));
        }
    }

    @Test void theAuthorityOfAnAccountIsExactlyItsRole_andAdminInheritsNoContentPower() {
        User u = new User();
        u.setRole(Role.USER);
        assertThat(u.getAuthorities()).extracting(Object::toString).containsExactly("ROLE_USER");
        u.setRole(Role.ADMIN);
        assertThat(u.getAuthorities()).extracting(Object::toString).containsExactly("ROLE_ADMIN");
        u.setRole(null);
        assertThat(u.getAuthorities()).extracting(Object::toString).containsExactly("ROLE_USER");
    }

    @Test void aNewAccountDefaultsToUser() {
        assertThat(User.builder().build().getRole()).isEqualTo(Role.USER);
    }
}
