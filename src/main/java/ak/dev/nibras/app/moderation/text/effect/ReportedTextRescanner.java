package ak.dev.nibras.app.moderation.text.effect;

import ak.dev.nibras.app.moderation.service.ModerationSubmission;
import ak.dev.nibras.app.moderation.text.job.RescanSource;
import ak.dev.nibras.app.moderation.text.service.TextModerationService;
import ak.dev.nibras.app.moderation.text.service.TextSurfaces;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * "Reported text is always looked at again" (BRIEF 7.5), the text twin of {@code ReportedMediaRescanner}. A user report on a message, comment, post
 * or profile maps the target to the text it shows, decides it once more with the current rules, keeps a text copy for the reviewer (30 days at most,
 * the only way chat text ever gets one) and asks the rescan lane to look again. The reporter is never passed in, and no text is logged.
 *
 * <p>Never throws: a failed look-up must not fail the report that triggered it (the report is the user's safety valve). Inert while the surfaces
 * are off ({@code snapshotReported} answers false).</p>
 */
@Slf4j
@Component
public class ReportedTextRescanner {

    private final ObjectProvider<RescanSource> sources;
    private final TextModerationService service;
    private final MeterRegistry meters;

    public ReportedTextRescanner(ObjectProvider<RescanSource> sources, TextModerationService service, MeterRegistry meters) {
        this.sources = sources;
        this.service = service;
        this.meters = meters;
    }

    /**
     * @param targetType a {@code ReportTargetType} name
     * @param targetId   the target's id, or null for a chat message
     * @param targetRef  the non-UUID reference of a chat message (its id as text); ignored when {@code targetId} is set
     * @return how many fields were decided again
     */
    public int onReport(String targetType, UUID targetId, String targetRef) {
        if (targetType == null) return 0;
        int done = 0;
        try {
            String entityType;
            String ref;
            switch (targetType.toUpperCase(Locale.ROOT)) {
                case "POST" -> { entityType = "POST"; ref = targetId == null ? null : targetId.toString(); }
                case "COMMENT" -> { entityType = "POST_COMMENT"; ref = targetId == null ? null : targetId.toString(); }
                case "MESSAGE" -> { entityType = "CHAT_MESSAGE"; ref = targetId != null ? targetId.toString() : targetRef; }
                case "USER" -> { entityType = "USER"; ref = targetId == null ? null : targetId + ":bio"; }
                default -> { return 0; }                    // research, question, answer, story, group: carry no text copy here (documented)
            }
            if (ref == null || ref.isBlank()) return 0;
            for (RescanSource s : sources.orderedStream().toList()) {
                if (!s.supports(entityType)) continue;
                Optional<RescanSource.Item> item = s.load(entityType, ref);
                if (item.isEmpty()) return 0;
                ModerationSubmission sub = item.get().submission();
                for (var f : sub.textFields()) {
                    String surface = TextSurfaces.of(sub.entityType(), f.name(), item.get().reply());
                    if (surface != null && service.snapshotReported(sub.authorId(), entityType, ref, surface, f.text())) done++;
                }
                break;
            }
        } catch (RuntimeException e) {
            log.warn("[MODTEXT] a report could not be looked at again ({})", e.getClass().getSimpleName());
        }
        if (done > 0) meters.counter("modtext.report_snapshot").increment(done);
        return done;
    }
}
