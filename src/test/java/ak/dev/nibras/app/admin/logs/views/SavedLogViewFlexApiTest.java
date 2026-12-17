package ak.dev.nibras.app.admin.logs.views;

import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.enums.Role;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.UUID;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CQRS + FlexAPI + Spring Data JDBC slice, end to end through the real MVC
 * stack, method security and a real PostgreSQL.
 *
 * <p>Runs only when {@code NIBRAS_TEST_DB_URL} points at a scratch database
 * (Liquibase builds the schema on first run), e.g.
 * {@code NIBRAS_TEST_DB_URL=jdbc:postgresql://localhost:5432/nibras_test} —
 * never at a database that holds real data.</p>
 */
@EnabledIfEnvironmentVariable(named = "NIBRAS_TEST_DB_URL", matches = ".+")
@SpringBootTest
@AutoConfigureMockMvc
class SavedLogViewFlexApiTest {

    @BeforeAll
    static void scratchDatabase() {
        System.setProperty("spring.datasource.url", System.getenv("NIBRAS_TEST_DB_URL"));
    }

    @Autowired MockMvc mvc;

    private User admin;
    private User plainUser;

    @BeforeEach
    void users() {
        admin = User.builder().id(UUID.randomUUID()).fname("A").lname("Admin").username("a_" + UUID.randomUUID())
                .email("a@example.com").role(Role.ADMIN).isEnabled(true).build();
        plainUser = User.builder().id(UUID.randomUUID()).fname("P").lname("User").username("p_" + UUID.randomUUID())
                .email("p@example.com").role(Role.USER).isEnabled(true).build();
    }

    @Test
    void listSeedsDefaultsThenCreateAndDeleteRoundTrip() throws Exception {
        mvc.perform(get("/api/v1/admin/logs/views").with(user(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(5))
                .andExpect(jsonPath("$[0].adminId").value(admin.getId().toString()));

        MvcResult created = mvc.perform(post("/api/v1/admin/logs/views").with(user(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        // a hostile client trying to write as someone else:
                        .content("{\"name\":\"  Mine  \",\"query\":\"store:audit\",\"adminId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("Mine"))
                .andExpect(jsonPath("$.adminId").value(admin.getId().toString()))
                .andReturn();
        String id = JsonPath.read(created.getResponse().getContentAsString(), "$.id");

        mvc.perform(get("/api/v1/admin/logs/views").with(user(admin)))
                .andExpect(jsonPath("$.length()").value(6));

        // someone else cannot delete it …
        mvc.perform(delete("/api/v1/admin/logs/views/" + id).with(user(adminOther())))
                .andExpect(status().isNotFound());
        // … the owner can
        mvc.perform(delete("/api/v1/admin/logs/views/" + id).with(user(admin)))
                .andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/admin/logs/views").with(user(admin)))
                .andExpect(jsonPath("$.length()").value(5));
    }

    @Test
    void invalidCommandIsRejectedBeforeTheHandlerRuns() throws Exception {
        mvc.perform(post("/api/v1/admin/logs/views").with(user(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"\",\"query\":\"store:audit\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
    }

    @Test
    void nonStaffIsForbiddenAndAnonymousIsUnauthenticated() throws Exception {
        mvc.perform(get("/api/v1/admin/logs/views").with(user(plainUser)))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/admin/logs/views"))
                .andExpect(status().isUnauthorized());
    }

    private User adminOther() {
        return User.builder().id(UUID.randomUUID()).fname("O").lname("Admin").username("o_" + UUID.randomUUID())
                .email("o@example.com").role(Role.ADMIN).isEnabled(true).build();
    }
}
