package ak.dev.nibras.app.signup.jobs;

import ak.dev.nibras.app.settings.data.erasure.AccountErasure;
import ak.dev.nibras.app.signup.data.SignupQueries;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.Map;
import java.util.UUID;

/**
 * Account deletion and phone data (BRIEF C11, AC20). Two idempotent steps, picked up by the erasure orchestrator like every other subsystem's:
 * the person stops being findable by phone at once, and at the purge every stored copy of their number (their own contact list, and other
 * people's copies of THEIR number), their interests and sign-up leftovers go.
 */
@Configuration
public class SignupErasureSteps {

    private record S(String name, AccountErasure.Phase phase, Body body) implements AccountErasure.Step {
        @Override public void run(UUID userId) { body.run(userId); }
    }

    @FunctionalInterface
    private interface Body { void run(UUID userId); }

    @Bean
    AccountErasure.Step signupDeactivateStep(NamedParameterJdbcTemplate jdbc) {
        return new S("signup.undiscoverable", AccountErasure.Phase.DEACTIVATE, u -> jdbc.update(
                "UPDATE users SET discoverable_by_phone = 'nobody', contacts_sync_enabled = false, notify_contact_joined = false WHERE id = :u",
                Map.of("u", u)));
    }

    @Bean
    AccountErasure.Step signupEraseStep(NamedParameterJdbcTemplate jdbc) {
        return new S("signup.contacts-and-interests", AccountErasure.Phase.ERASE, u -> {
            String me = u.toString();
            jdbc.queryForList(SignupQueries.C11_ERASE_COPIES, Map.of("me", me));              // other people's copies of this number
            jdbc.update("DELETE FROM contact_edges WHERE owner_id = CAST(:me AS uuid)", Map.of("me", me));
            jdbc.update("DELETE FROM contact_upload_flags WHERE user_id = CAST(:me AS uuid)", Map.of("me", me));
            jdbc.update("DELETE FROM user_interests WHERE user_id = CAST(:me AS uuid)", Map.of("me", me));
            jdbc.update("DELETE FROM user_contact_hashes WHERE owner_id = CAST(:me AS uuid)", Map.of("me", me));
            // the number itself and the birth date leave the row (the HMAC/ciphertext were only needed to sign in and to be found)
            jdbc.update("UPDATE users SET phone_hmac = NULL, phone_enc = NULL, phone_hmac_version = NULL, birth_date = NULL WHERE id = CAST(:me AS uuid)",
                    Map.of("me", me));
        });
    }
}
