package ak.dev.nibras.app.moderation.text.erase;

import ak.dev.nibras.app.moderation.text.config.TextModProperties;
import ak.dev.nibras.app.moderation.text.store.AppealStore;
import ak.dev.nibras.app.moderation.text.store.DecisionStore;
import ak.dev.nibras.app.moderation.text.store.ReviewStore;
import ak.dev.nibras.app.moderation.text.store.StrikeStore;
import ak.dev.nibras.app.settings.data.erasure.AccountErasure;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

/**
 * Account deletion and text moderation v2 (BRIEF 5.8, decision X13): one idempotent step in the ERASE phase. Users are soft-deleted and anonymised,
 * so no foreign key cascade fires; the step deletes by hand the person's text copies (always, unless a legal hold keeps that one decision), their
 * appeals, strikes and decision rows. A decision under legal hold keeps its review copy, its appeal and its strike until the hold is lifted.
 * Only when the owner switched the legacy purge on, the raw text of the person's old cases in {@code moderation_case_fields} is cleared too.
 */
@Configuration
public class TextModErasureSteps {

    private record S(String name, AccountErasure.Phase phase, Body body) implements AccountErasure.Step {
        @Override
        public void run(UUID userId) {
            body.run(userId);
        }
    }

    @FunctionalInterface
    private interface Body {
        void run(UUID userId);
    }

    @Bean
    AccountErasure.Step modtextEraseStep(ReviewStore reviews, AppealStore appeals, StrikeStore strikes, DecisionStore decisions, JdbcTemplate jdbc, TextModProperties props) {
        return new S("modtext.erase", AccountErasure.Phase.ERASE, u -> erase(u, reviews, appeals, strikes, decisions, jdbc, props));
    }

    /** The body, public for the tests. The order matters only for the counts: the decision delete cascades to whatever is left. */
    public static void erase(UUID userId, ReviewStore reviews, AppealStore appeals, StrikeStore strikes, DecisionStore decisions, JdbcTemplate jdbc, TextModProperties props) {
        reviews.deleteForUser(userId);
        appeals.deleteForUser(userId);
        strikes.deleteForUser(userId);
        decisions.deleteForUser(userId);
        if (props.legacyCaseTextPurgeOn() && jdbc != null) {
            jdbc.update("UPDATE moderation_case_fields f SET text = '' FROM moderation_cases c WHERE c.id = f.case_id AND f.text <> '' AND c.author_id = ?", userId);
        }
    }
}
