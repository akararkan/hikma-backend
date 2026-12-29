package ak.dev.nibras.app.settings.safety.service;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.moderation.safety.ReportedMediaRescanner;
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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** "Reported media — always re-checked": a NEW report on a post/story/user queues a re-scan of the media it shows. */
class ReportServiceMediaRescanTest {

    ReportRepository repo;
    ReportEvidenceService evidence;
    ReportedMediaRescanner rescanner;
    ReportService service;
    final UUID reporter = UUID.randomUUID(), target = UUID.randomUUID();

    @BeforeEach
    void wire() {
        repo = mock(ReportRepository.class);
        evidence = mock(ReportEvidenceService.class);
        rescanner = mock(ReportedMediaRescanner.class);
        service = new ReportService(repo, mock(RateLimiter.class), evidence);
        ReflectionTestUtils.setField(service, "mediaRescanner", rescanner);
        when(repo.save(any(Report.class))).thenAnswer(i -> i.getArgument(0));
        when(repo.findFirstByReporterIdAndGroupKeyAndStateIn(any(), any(), any())).thenReturn(Optional.empty());
    }

    @Test
    void aNewPostReportQueuesTheRescanOfItsMedia() {
        service.submit(reporter, ReportTargetType.POST, target, ReportReason.valueOf(ReportReason.values()[0].name()), "x");
        verify(rescanner).onReport("POST", target);
    }

    @Test
    void aDuplicateOpenReportDoesNotRescanAgain() {
        Report existing = Report.builder().reporterId(reporter).targetType(ReportTargetType.POST).targetId(target)
                .reason(ReportReason.values()[0]).state(ReportState.SUBMITTED).build();
        when(repo.findFirstByReporterIdAndGroupKeyAndStateIn(any(), any(), any())).thenReturn(Optional.of(existing));
        service.submit(reporter, ReportTargetType.POST, target, ReportReason.values()[0], "x");
        verifyNoInteractions(rescanner);
    }

    @Test
    void aTargetWithoutAnIdIsNeverRescanned() {
        service.submit(reporter, ReportTargetType.MESSAGE, null, "1234567890", ReportReason.values()[0], "x");
        verifyNoInteractions(rescanner);
    }

    @Test
    void aFailingRescanNeverFailsTheReport() {
        doThrow(new IllegalStateException("scorer down")).when(rescanner).onReport(any(), any());
        assertDoesNotThrow(() -> service.submit(reporter, ReportTargetType.STORY, target, ReportReason.values()[0], "x"));
        verify(evidence).snapshotIfAbsent(any());
    }

    @Test
    void withTheLayerAbsentReportsWorkAsBefore() {
        ReflectionTestUtils.setField(service, "mediaRescanner", null);
        assertDoesNotThrow(() -> service.submit(reporter, ReportTargetType.POST, target, ReportReason.values()[0], "x"));
    }
}
