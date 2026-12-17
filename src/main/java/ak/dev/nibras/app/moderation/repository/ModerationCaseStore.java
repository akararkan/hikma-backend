package ak.dev.nibras.app.moderation.repository;

import ak.dev.nibras.app.moderation.entity.ModerationCase;
import ak.dev.nibras.app.moderation.entity.ModerationCaseField;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Loads and stores a {@link ModerationCase} together with its fields.
 *
 * <p>Case and fields are two tables and two repositories. A case is read far
 * more often than its fields are needed (queues, sweeps, counters), so the
 * fields are fetched only on request, and saving a case writes only the fields
 * that are new or were changed — one batch, no delete-and-reinsert.</p>
 */
@Component
@RequiredArgsConstructor
public class ModerationCaseStore {

    private final ModerationCaseRepository cases;
    private final ModerationCaseFieldRepository fields;

    @Transactional(readOnly = true)
    public Optional<ModerationCase> findWithFields(UUID id) {
        Optional<ModerationCase> found = cases.findById(id);
        found.ifPresent(c -> c.setFields(new ArrayList<>(fields.findStoredOrderByCaseId(id))));
        return found;
    }

    /** Fetches the fields of a case that was read without them (no-op when already loaded). */
    @Transactional(readOnly = true)
    public void loadFields(ModerationCase moderationCase) {
        if (!moderationCase.fieldsLoaded()) {
            moderationCase.setFields(new ArrayList<>(fields.findStoredOrderByCaseId(moderationCase.getId())));
        }
    }

    /**
     * Saves the case and, when its fields are loaded, every field that is new
     * or carries an unsaved decision.
     */
    @Transactional
    public ModerationCase save(ModerationCase moderationCase) {
        ModerationCase saved = cases.save(moderationCase);
        if (saved.fieldsLoaded()) {
            List<ModerationCaseField> pending = new ArrayList<>();
            for (ModerationCaseField field : saved.getFields()) {
                if (field.getId() == null || field.isDirty()) {
                    field.setModerationCaseId(saved.getId());
                    pending.add(field);
                }
            }
            if (!pending.isEmpty()) {
                fields.saveAll(pending);
                pending.forEach(field -> field.setDirty(false));
            }
        }
        return saved;
    }
}
