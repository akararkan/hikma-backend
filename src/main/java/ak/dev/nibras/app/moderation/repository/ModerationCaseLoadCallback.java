package ak.dev.nibras.app.moderation.repository;

import ak.dev.nibras.app.moderation.entity.ModerationCase;
import org.springframework.data.relational.core.mapping.event.AfterConvertCallback;
import org.springframework.stereotype.Component;

/**
 * A case materialised from a row carries no fields yet — this makes that state
 * explicit ({@code fields == null}) so reading them without loading fails
 * loudly instead of looking like "this case has no fields".
 *
 * <p>Deliberately dependency-free: entity callbacks are collected while the
 * JDBC template itself is being created, so a callback that needs a
 * repository would be a circular reference.</p>
 */
@Component
class ModerationCaseLoadCallback implements AfterConvertCallback<ModerationCase> {

    @Override
    public ModerationCase onAfterConvert(ModerationCase aggregate) {
        aggregate.markFieldsUnloaded();
        return aggregate;
    }
}
