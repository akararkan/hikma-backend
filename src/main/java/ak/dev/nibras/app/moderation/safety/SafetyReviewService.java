package ak.dev.nibras.app.moderation.safety;

import ak.dev.nibras.app.moderation.entity.ModerationCase;
import ak.dev.nibras.app.moderation.entity.ModerationCaseField;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.enums.ModerationStatus;
import ak.dev.nibras.app.moderation.enums.ModerationVerdict;
import ak.dev.nibras.app.moderation.repository.ModerationCaseRepository;
import ak.dev.nibras.app.moderation.repository.ModerationCaseStore;
import ak.dev.nibras.app.audit.enums.AuditOperation;
import ak.dev.nibras.app.audit.service.AuditLogService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Bridges fusion outcomes into the EXISTING human queue ({@code moderation_cases}, entity type MEDIA_IMAGE) and
 * brings human verdicts back to {@code media_moderation} — so reviewers use the screen they already know, an
 * auto-rejection is appealable by construction (a person confirms it), and a decision lifts or keeps the hold.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SafetyReviewService {

    private final ModerationCaseStore caseStore;
    private final ModerationCaseRepository caseRepository;
    private final MediaModerationStore store;
    private final MediaHoldService holds;
    private final AuditLogService audit;

    /**
     * Files (or reuses) an IN_REVIEW case for the asset and returns its id. Idempotent: an open case for the same
     * asset is reused — a rescan must not pile up duplicates in the queue.
     */
    @Transactional
    public UUID fileCase(UUID assetId, UUID ownerId, String imageRef, FusionDecision d,
                         Map<Category, Double> sg2Scores, Double firstScore, String modelVersion) {
        Optional<ModerationCase> open = caseRepository
                .findFirstByEntityTypeAndEntityRefOrderByRevisionDesc(ModeratedEntityType.MEDIA_IMAGE, assetId.toString())
                .filter(c -> c.getStatus() == ModerationStatus.IN_REVIEW || c.getStatus() == ModerationStatus.PENDING);
        if (open.isPresent()) return open.get().getId();

        Category top = d.triggered().isEmpty() ? Category.SEXUAL : d.triggered().get(0);
        double topScore = topScore(top, sg2Scores, firstScore);
        ModerationCase c = ModerationCase.builder()
                .entityType(ModeratedEntityType.MEDIA_IMAGE)
                .entityRef(assetId.toString())
                .authorId(ownerId)
                .status(ModerationStatus.IN_REVIEW)
                .decidedAt(LocalDateTime.now())
                .decidedBy("system")
                .modelVersion(cut(modelVersion, 80))
                .maxLabel(top.name().toLowerCase(Locale.ROOT))
                .maxScore(topScore)
                .reasonCode("SG2_" + d.outcome().name())
                .reason(cut(d.ruleFired() + " | " + String.join(",", d.reasons()), 500))
                .slaBreached(false)
                .build();
        c.addField(ModerationCaseField.builder()
                .fieldName("image")
                .text(imageRef == null ? "(media " + assetId + ")" : imageRef)
                .verdict(ModerationVerdict.REVIEW)
                .maxLabel(top.name().toLowerCase(Locale.ROOT))
                .maxScore(topScore)
                .scoresJson(scoresJson(sg2Scores, firstScore))
                .build());
        UUID id = caseStore.save(c).getId();
        log.info("[SAFETY] review case {} filed for asset {} ({} / {}, priority {})", id, assetId, d.outcome(), d.ruleFired(), d.priority());
        return id;
    }

    /** A person decided the MEDIA_IMAGE case: lift or confirm the hold. Called by {@code MediaImageModerationApplier}. */
    public void onHumanDecision(UUID assetId, boolean approved, String by) {
        try {
            boolean changed = store.setState(assetId, approved ? MediaModerationStore.APPROVED : MediaModerationStore.REJECTED,
                    by == null ? "human" : by);
            holds.invalidate(assetId);
            if (changed) {
                audit.record(null, by, AuditOperation.SYSTEM, "MEDIA_MODERATION", assetId,
                        "human decision on second-opinion hold: " + (approved ? "APPROVED" : "REJECTED"));
            }
        } catch (Exception e) {
            // The case decision itself already succeeded; the sweeper / next scan reconciles the state row.
            log.warn("[SAFETY] could not record human decision for {}: {}", assetId, e.getMessage());
        }
    }

    private static String cut(String s, int n) { return s == null ? null : s.length() <= n ? s : s.substring(0, n); }

    static double topScore(Category top, Map<Category, Double> sg2, Double first) {
        Double s = sg2 == null ? null : sg2.get(top);
        if (s == null && top == Category.SEXUAL) s = first;
        return s == null ? 0.0 : s;
    }

    static String scoresJson(Map<Category, Double> sg2, Double first) {
        StringBuilder sb = new StringBuilder("{");
        boolean any = false;
        if (first != null) { sb.append(String.format(Locale.ROOT, "\"first.sexual\":%.4f", first)); any = true; }
        if (sg2 != null) {
            for (Category c : sg2.keySet().stream().sorted(Comparator.comparing(Enum::name)).toList()) {
                if (any) sb.append(',');
                sb.append(String.format(Locale.ROOT, "\"sg2.%s\":%.4f", c.name().toLowerCase(Locale.ROOT), sg2.get(c)));
                any = true;
            }
        }
        return sb.append('}').toString();
    }
}
