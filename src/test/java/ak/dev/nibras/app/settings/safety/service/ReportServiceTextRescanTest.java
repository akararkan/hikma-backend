package ak.dev.nibras.app.settings.safety.service;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.moderation.text.effect.ReportedTextRescanner;
import ak.dev.nibras.app.settings.safety.entity.Report;
import ak.dev.nibras.app.settings.safety.enums.ReportReason;
import ak.dev.nibras.app.settings.safety.enums.ReportState;
import ak.dev.nibras.app.settings.safety.enums.ReportTargetType;
import ak.dev.nibras.app.settings.safety.repository.ReportRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** "Reported text is always looked at again": a NEW report on a message, comment, post or profile asks for a text copy and a rescan; nothing else changes. */
class ReportServiceTextRescanTest {

    ReportRepository repo;
    ReportedTextRescanner text;
    ReportService service;
    final UUID reporter = UUID.randomUUID(), target = UUID.randomUUID();

    @BeforeEach
    void wire() {
        repo = mock(ReportRepository.class);
        text = mock(ReportedTextRescanner.class);
        service = new ReportService(repo, mock(RateLimiter.class), mock(ReportEvidenceService.class));
        ReflectionTestUtils.setField(service, "textRescanner", text);
        when(repo.save(any(Report.class))).thenAnswer(i -> i.getArgument(0));
        when(repo.findFirstByReporterIdAndGroupKeyAndStateIn(any(), any(), any())).thenReturn(Optional.empty());
    }

    @Test
    void aNewCommentReportAsksForTheTextCopyAndNeverPassesTheReporter() {
        service.submit(reporter, ReportTargetType.COMMENT, target, ReportReason.values()[0], "x");
        verify(text).onReport("COMMENT", target, null);
    }

    @Test
    void aChatMessageReportCarriesItsNonUuidReference() {
        service.submit(reporter, ReportTargetType.MESSAGE, null, "1234567890", ReportReason.values()[0], "x");
        verify(text).onReport(org.mockito.ArgumentMatchers.eq("MESSAGE"), isNull(), org.mockito.ArgumentMatchers.eq("1234567890"));
    }

    @Test
    void aDuplicateOpenReportDoesNotAskAgain() {
        Report existing = Report.builder().reporterId(reporter).targetType(ReportTargetType.POST).targetId(target)
                .reason(ReportReason.values()[0]).state(ReportState.SUBMITTED).build();
        when(repo.findFirstByReporterIdAndGroupKeyAndStateIn(any(), any(), any())).thenReturn(Optional.of(existing));
        service.submit(reporter, ReportTargetType.POST, target, ReportReason.values()[0], "x");
        verifyNoInteractions(text);
    }

    @Test
    void aFailingLookupNeverFailsTheReportAndWithTheHookAbsentReportsWorkAsBefore() {
        doThrow(new IllegalStateException("down")).when(text).onReport(any(), any(), any());
        assertDoesNotThrow(() -> service.submit(reporter, ReportTargetType.USER, target, ReportReason.values()[0], "x"));
        ReflectionTestUtils.setField(service, "textRescanner", null);
        assertDoesNotThrow(() -> service.submit(reporter, ReportTargetType.POST, target, ReportReason.values()[0], "x"));
    }
}
