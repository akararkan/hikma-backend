package ak.dev.nibras.app.chat.extras;

import ak.dev.nibras.app.chat.cassandra.entity.MessageByIdEntity;
import ak.dev.nibras.app.chat.enums.MessageType;
import ak.dev.nibras.app.chat.search.service.ChatSearchService;
import ak.dev.nibras.app.chat.util.ChatModeration;
import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.ResultSet;
import com.datastax.oss.driver.api.core.cql.Row;
import com.datastax.oss.driver.api.core.cql.SimpleStatement;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * BF1: re-indexes OLD chat messages through the normalizer-based chat search (CH2 added the folded {@code bodyLoose}
 * field — messages indexed before it exist only in strict form, so "ڕێبوار" does not find "ريبوار" in them until this
 * job has run). Resumable, throttled, one instance at a time:
 *
 * <ul>
 *   <li>Walks {@code message_by_id} with the driver's paging; the PAGING STATE is the cursor, stored in
 *       {@code chat_maintenance_jobs.cursor_text} after every page — a restart resumes exactly there.</li>
 *   <li>A page of N messages is followed by a pause of N / perSecond seconds, enforced through the job's lease (no
 *       thread sleeps; the rate is admin-adjustable while running).</li>
 *   <li>Indexable = TEXT-bearing, not deleted, not SYSTEM, not held for moderation; anything else on the page is
 *       REMOVED from the index (it should never have been there).</li>
 *   <li>A failing page (Elasticsearch down) keeps the cursor and is retried 30 s later — nothing is skipped.</li>
 * </ul>
 */
@Slf4j
@Component
public class ChatSearchReindexJob {

    static final int LEASE_SECONDS = 120;

    private final ChatMaintenanceJobs jobs;
    private final ChatExtrasProperties props;
    private final CqlSession session;
    private final ChatSearchService search;
    private final MeterRegistry meters;

    public ChatSearchReindexJob(ChatMaintenanceJobs jobs, ChatExtrasProperties props, @Lazy CqlSession session,
                                @Lazy ChatSearchService search, MeterRegistry meters) {
        this.jobs = jobs; this.props = props; this.session = session; this.search = search; this.meters = meters;
    }

    /** Polls for a RUNNING job whose lease (incl. the throttle pause) has run out and does ONE page of it. */
    @Scheduled(fixedDelay = 2_000L, initialDelay = 60_000L)
    public void tick() {
        Optional<ChatMaintenanceJobs.Job> leased;
        try {
            leased = jobs.leaseRunning(ChatMaintenanceJobs.SEARCH_REINDEX, LEASE_SECONDS);
        } catch (RuntimeException e) {
            log.debug("[CHAT-REINDEX] lease check failed: {}", e.toString());
            return;
        }
        leased.ifPresent(this::runPage);
    }

    /** One page. Package-private for tests. */
    void runPage(ChatMaintenanceJobs.Job job) {
        int batch = props.getReindex().getBatchSize();
        Page page;
        try {
            page = read(job.cursor(), batch);
        } catch (RuntimeException e) {
            log.warn("[CHAT-REINDEX] job {} read failed (retrying): {}", job.id(), e.toString());
            jobs.batchFailed(job.id(), "read: " + e.getMessage());
            return;
        }
        int indexed;
        try {
            indexed = apply(page.messages());
        } catch (RuntimeException e) {
            log.warn("[CHAT-REINDEX] job {} index failed (retrying): {}", job.id(), e.toString());
            jobs.batchFailed(job.id(), "index: " + e.getMessage());
            return;
        }
        meters.counter("chat.search.reindex", "result", "indexed").increment(indexed);
        if (page.nextCursor() == null) {
            jobs.progress(job.id(), job.cursor(), page.messages().size(), 0, 0);
            jobs.finish(job.id(), "DONE");
            log.info("[CHAT-REINDEX] job {} done ({} messages)", job.id(), job.processed() + page.messages().size());
            return;
        }
        jobs.progress(job.id(), page.nextCursor(), page.messages().size(), 0,
                throttleMillis(page.messages().size(), Math.max(1, job.perSecond())));
    }

    /** Writes the indexable messages and removes the rest of the page from the index. Returns how many were indexed. */
    int apply(List<MessageByIdEntity> messages) {
        List<MessageByIdEntity> index = new ArrayList<>();
        List<Long> remove = new ArrayList<>();
        for (MessageByIdEntity m : messages) {
            if (indexable(m)) index.add(m);
            else if (m.getMessageId() != null) remove.add(m.getMessageId());
        }
        int n = search.indexBatch(index);
        if (!remove.isEmpty()) search.deleteBatch(remove);
        return n;
    }

    static boolean indexable(MessageByIdEntity m) {
        return m != null && m.getMessageId() != null
                && !Boolean.TRUE.equals(m.getDeleted())
                && !MessageType.SYSTEM.name().equals(m.getType())
                && StringUtils.hasText(m.getBody())
                && !ChatModeration.held(m.getModerationStatus());
    }

    record Page(List<MessageByIdEntity> messages, String nextCursor) {}

    Page read(String cursor, int batch) {
        SimpleStatement st = SimpleStatement.newInstance(
                "SELECT message_id, conversation_id, sender_id, type, body, deleted, moderation_status, created_at FROM message_by_id")
                .setPageSize(batch);
        if (cursor != null && !cursor.isBlank()) st = st.setPagingState(ByteBuffer.wrap(Base64.getDecoder().decode(cursor)));
        ResultSet rs = session.execute(st);
        List<MessageByIdEntity> out = new ArrayList<>(batch);
        int remaining = rs.getAvailableWithoutFetching();
        for (int i = 0; i < remaining; i++) {
            Row r = rs.one();
            if (r == null) break;
            out.add(MessageByIdEntity.builder()
                    .messageId(r.getLong("message_id"))
                    .conversationId(r.getUuid("conversation_id"))
                    .senderId(r.getUuid("sender_id"))
                    .type(r.getString("type"))
                    .body(r.getString("body"))
                    .deleted(r.isNull("deleted") ? null : r.getBoolean("deleted"))
                    .moderationStatus(r.getString("moderation_status"))
                    .createdAt(r.getInstant("created_at"))
                    .build());
        }
        ByteBuffer next = rs.getExecutionInfo().getPagingState();
        String nextCursor = next == null ? null : Base64.getEncoder().encodeToString(toBytes(next));
        return new Page(out, nextCursor);
    }

    private static byte[] toBytes(ByteBuffer b) {
        ByteBuffer d = b.duplicate();
        byte[] out = new byte[d.remaining()];
        d.get(out);
        return out;
    }

    /** N messages at perSecond → the pause before the next page (capped at one minute). */
    static long throttleMillis(int done, int perSecond) {
        return Math.min(60_000L, Math.max(0L, (long) done * 1000L / Math.max(1, perSecond)));
    }

    // ── admin API ───────────────────────────────────────────────────────────

    public Optional<ChatMaintenanceJobs.Job> start(UUID adminId, Integer perSecond) {
        int ps = perSecond == null || perSecond < 1 ? props.getReindex().getDefaultPerSecond() : Math.min(perSecond, 5000);
        return jobs.start(ChatMaintenanceJobs.SEARCH_REINDEX, adminId, ps);
    }
}
