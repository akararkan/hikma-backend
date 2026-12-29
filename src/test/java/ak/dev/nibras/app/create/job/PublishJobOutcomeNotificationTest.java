package ak.dev.nibras.app.create.job;

import ak.dev.nibras.app.common.notification.NotificationKind;
import ak.dev.nibras.app.create.job.PublishJobModel.JobRow;
import ak.dev.nibras.app.post.cassandra.service.CassandraNotificationService;
import ak.dev.nibras.app.post.cassandra.service.CassandraNotificationService.DeliverRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** The owner is told when an upload is live, under review or not approved — never the moderation scores. */
@SuppressWarnings("unchecked")
class PublishJobOutcomeNotificationTest {

    CassandraNotificationService notifier = mock(CassandraNotificationService.class);
    PublishJobService service;
    UUID user = UUID.randomUUID(), job = UUID.randomUUID(), target = UUID.randomUUID();

    @BeforeEach void setUp() {
        service = new PublishJobService(null, null, null, null, null, null, new ObjectMapper(), null, null, null, null, null, null,
                mock(ObjectProvider.class), mock(ObjectProvider.class), mock(ObjectProvider.class), mock(ObjectProvider.class), mock(ObjectProvider.class), null);
        service.setOutcomeNotifier(notifier);
    }

    private JobRow row(String kind, JobState state) {
        return new JobRow(job, user, kind, state, null, "k", 100, 0, null, null, null, null, "MODERATION_NOT_APPROVED", kind, target, 0, null,
                null, null, null, 1, Instant.now(), Instant.now(), null);
    }

    private DeliverRequest sent() {
        ArgumentCaptor<DeliverRequest> c = ArgumentCaptor.forClass(DeliverRequest.class);
        verify(notifier).deliverAsync(c.capture());
        return c.getValue();
    }

    @Test void aPublishedReelNotifiesTheOwnerAndOpensTheReel() {
        service.notifyOutcome(row("REEL", JobState.PUBLISHED));
        DeliverRequest r = sent();
        assertThat(r.kind()).isEqualTo(NotificationKind.CONTENT_PUBLISHED);
        assertThat(r.userId()).isEqualTo(user);
        assertThat(r.resourceType()).isEqualTo("Reel");
        assertThat(r.resourceId()).isEqualTo(target);
        assertThat(r.actorId()).isNull();
        assertThat(r.body()).isEqualTo("Your reel is now live.");
    }

    @Test void underReviewAndRejectedOpenTheUploadJobAndRevealNothingAboutWhy() {
        service.notifyOutcome(row("POST", JobState.MODERATION_PENDING));
        DeliverRequest review = sent();
        assertThat(review.kind()).isEqualTo(NotificationKind.CONTENT_REVIEW);
        assertThat(review.resourceType()).isEqualTo("UploadJob");
        assertThat(review.resourceId()).isEqualTo(job);
        reset(notifier);
        service.notifyOutcome(row("STORY", JobState.REJECTED));
        DeliverRequest rejected = sent();
        assertThat(rejected.kind()).isEqualTo(NotificationKind.CONTENT_REVIEW);
        assertThat(rejected.body()).isEqualTo("Your story wasn't approved.").doesNotContain("NSFW").doesNotContain("score");
    }

    @Test void otherStatesAndNonContentKindsAreIgnored() {
        service.notifyOutcome(row("POST", JobState.UPLOADING));
        service.notifyOutcome(row("POST", JobState.FAILED_RETRYABLE));
        service.notifyOutcome(row("AVATAR", JobState.PUBLISHED));
        service.notifyOutcome(row("COVER", JobState.REJECTED));
        verifyNoInteractions(notifier);
    }

    @Test void noNotifierMeansNothingHappensAndNeverBreaksThePipeline() {
        service.setOutcomeNotifier(null);
        service.notifyOutcome(row("POST", JobState.PUBLISHED));
        doThrow(new IllegalStateException("cassandra down")).when(notifier).deliverAsync(any(DeliverRequest.class));
        service.setOutcomeNotifier(notifier);
        service.notifyOutcome(row("POST", JobState.PUBLISHED));          // swallowed
    }
}
