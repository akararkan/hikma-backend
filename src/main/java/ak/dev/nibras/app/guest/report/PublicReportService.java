package ak.dev.nibras.app.guest.report;

import ak.dev.nibras.app.settings.safety.entity.Report;
import ak.dev.nibras.app.settings.safety.enums.ReportState;
import ak.dev.nibras.app.settings.safety.enums.Resolution;
import ak.dev.nibras.app.settings.safety.repository.ReportRepository;
import ak.dev.nibras.app.settings.safety.service.ReportEvidenceService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Stores a public (guest) report in the SAME table and queue as the signed-in reports: {@code reporter_id} is null, {@code source} is
 * {@code PUBLIC_FORM}, the optional e-mail is in {@code contact_email}. Moderators see it in the admin report queue like any other; an anonymous
 * report never counts as a distinct reporter (COUNT(DISTINCT reporter_id) ignores null). Nothing is logged here: the text and the e-mail live in that row only.
 * The media re-scan that a signed-in report triggers is NOT started from an anonymous request.
 */
@Service
public class PublicReportService {

    public static final String SOURCE = "PUBLIC_FORM";

    private final ReportRepository repo;
    private final ReportEvidenceService evidence;

    public PublicReportService(ReportRepository repo, ReportEvidenceService evidence) {
        this.repo = repo;
        this.evidence = evidence;
    }

    @Transactional
    public Report store(GuestReportTargets.Target t, PublicReportRequest r) {
        Report saved = repo.save(Report.builder()
                .reporterId(null)
                .source(SOURCE)
                .targetType(t.type())
                .targetId(t.id())
                .reason(r.reason)
                .details(r.details)
                .contactEmail(r.contactEmail)
                .state(ReportState.SUBMITTED)
                .resolution(Resolution.NONE)
                .groupKey(t.id() + ":" + r.reason.name())
                .build());
        evidence.snapshotIfAbsent(saved);
        return saved;
    }
}
