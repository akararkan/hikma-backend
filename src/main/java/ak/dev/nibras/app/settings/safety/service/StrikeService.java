package ak.dev.nibras.app.settings.safety.service;

import ak.dev.nibras.app.settings.safety.entity.UserStrike;
import ak.dev.nibras.app.settings.safety.repository.UserStrikeRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Decaying strike ledger (spec §18). Strikes expire after 90 days; a user's
 * "active" strike count is what drives automated restrictions.
 */
@Service
@RequiredArgsConstructor
public class StrikeService {

    private final UserStrikeRepository repo;
    /** Strikes of text moderation v2 (docs/moderation/): a read-through, so one count covers both kinds. */
    private final ak.dev.nibras.app.moderation.text.store.StrikeStore textStrikes;

    /** Only the non-expired strikes a user currently carries. */
    @Transactional(readOnly = true)
    public List<UserStrike> myStrikes(UUID userId) {
        return repo.findByUserIdOrderByIssuedAtDesc(userId).stream()
                .filter(UserStrike::isActive)
                .toList();
    }

    @Transactional(readOnly = true)
    public long activeCount(UUID userId) {
        // the report-based strikes plus the active strikes of text moderation v2 (pending and cancelled ones do not count)
        return repo.countActive(userId, LocalDateTime.now()) + textStrikes.activeCount(userId, java.time.Instant.now());
    }

    /**
     * Issue a strike (called by moderation flows). 90-day decay is applied by
     * the entity's {@code @BeforeInsert} hook.
     */
    @Transactional
    public UserStrike issueStrike(UUID userId, UUID reportId, String reason) {
        return repo.save(UserStrike.builder()
                .userId(userId)
                .reportId(reportId)
                .reason(reason)
                .build());
    }
}
