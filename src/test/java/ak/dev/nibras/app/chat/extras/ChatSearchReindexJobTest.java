package ak.dev.nibras.app.chat.extras;

import ak.dev.nibras.app.chat.cassandra.entity.MessageByIdEntity;
import ak.dev.nibras.app.chat.search.service.ChatSearchService;
import com.datastax.oss.driver.api.core.CqlSession;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** BF1: the chat search re-index — what is indexed, resumability, throttling through the lease. */
class ChatSearchReindexJobTest {

    ChatMaintenanceJobs jobs = mock(ChatMaintenanceJobs.class);
    ChatSearchService search = mock(ChatSearchService.class);
    ChatExtrasProperties props = new ChatExtrasProperties();

    private static MessageByIdEntity m(long id, String type, String body, Boolean deleted, String moderation) {
        return MessageByIdEntity.builder().messageId(id).conversationId(UUID.randomUUID()).senderId(UUID.randomUUID())
                .type(type).body(body).deleted(deleted).moderationStatus(moderation).createdAt(Instant.now()).build();
    }

    @Test
    void onlyLivePublishedTextIsIndexable() {
        assertTrue(ChatSearchReindexJob.indexable(m(1, "TEXT", "ڕێبوار", null, null)));
        assertTrue(ChatSearchReindexJob.indexable(m(2, "IMAGE", "caption", false, null)), "a caption is searchable");
        assertFalse(ChatSearchReindexJob.indexable(m(3, "TEXT", "x", true, null)), "deleted");
        assertFalse(ChatSearchReindexJob.indexable(m(4, "SYSTEM", "Aram joined", null, null)));
        assertFalse(ChatSearchReindexJob.indexable(m(5, "IMAGE", "  ", null, null)), "no text");
        assertFalse(ChatSearchReindexJob.indexable(null));
    }

    @Test
    void aPageIndexesTheIndexableAndRemovesTheRest() {
        ChatSearchReindexJob job = new ChatSearchReindexJob(jobs, props, mock(CqlSession.class), search, new SimpleMeterRegistry());
        when(search.indexBatch(any())).thenAnswer(i -> ((java.util.Collection<?>) i.getArgument(0)).size());
        int n = job.apply(List.of(m(1, "TEXT", "a", null, null), m(2, "TEXT", "b", true, null), m(3, "SYSTEM", "c", null, null)));
        assertEquals(1, n);
        verify(search).deleteBatch(List.of(2L, 3L));
    }

    @Test
    void progressCarriesTheCursorAndTheThrottlePauseAndTheLastPageFinishes() {
        ChatSearchReindexJob job = spy(new ChatSearchReindexJob(jobs, props, mock(CqlSession.class), search, new SimpleMeterRegistry()));
        UUID id = UUID.randomUUID();
        ChatMaintenanceJobs.Job running = new ChatMaintenanceJobs.Job(id, ChatMaintenanceJobs.SEARCH_REINDEX, "RUNNING", "c0",
                0, 0, 100, null, null, Instant.now(), Instant.now(), null);
        List<MessageByIdEntity> page = List.of(m(1, "TEXT", "a", null, null), m(2, "TEXT", "b", null, null));
        doReturn(new ChatSearchReindexJob.Page(page, "c1")).when(job).read("c0", props.getReindex().getBatchSize());
        job.runPage(running);
        verify(jobs).progress(id, "c1", 2, 0, 20L);                       // 2 messages at 100/s → 20 ms
        verify(jobs, never()).finish(any(), any());

        doReturn(new ChatSearchReindexJob.Page(page, null)).when(job).read("c0", props.getReindex().getBatchSize());
        job.runPage(running);
        verify(jobs).finish(id, "DONE");
    }

    @Test
    void aFailingPageKeepsTheCursorForARetry() {
        ChatSearchReindexJob job = spy(new ChatSearchReindexJob(jobs, props, mock(CqlSession.class), search, new SimpleMeterRegistry()));
        UUID id = UUID.randomUUID();
        ChatMaintenanceJobs.Job running = new ChatMaintenanceJobs.Job(id, ChatMaintenanceJobs.SEARCH_REINDEX, "RUNNING", "c5",
                10, 0, 50, null, null, Instant.now(), Instant.now(), null);
        doReturn(new ChatSearchReindexJob.Page(List.of(m(1, "TEXT", "a", null, null)), "c6")).when(job).read(eq("c5"), anyInt());
        when(search.indexBatch(any())).thenThrow(new RuntimeException("es down"));
        job.runPage(running);
        verify(jobs).batchFailed(eq(id), contains("es down"));
        verify(jobs, never()).progress(any(), any(), anyLong(), anyLong(), anyLong());
    }

    @Test
    void throttleMath() {
        assertEquals(4000, ChatSearchReindexJob.throttleMillis(200, 50));
        assertEquals(0, ChatSearchReindexJob.throttleMillis(0, 50));
        assertEquals(60_000, ChatSearchReindexJob.throttleMillis(1_000_000, 1), "capped at a minute");
    }
}
