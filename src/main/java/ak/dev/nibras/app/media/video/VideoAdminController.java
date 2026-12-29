package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.media.video.VideoModel.Lane;
import ak.dev.nibras.app.media.video.VideoModel.Status;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Operator surface (spec §15, runbook): health numbers, single re-run, throttled / pausable backfill by cursor,
 * dead-letter replay, explicit AV1 promotion. Everything is reversible: backfill writes a NEW processing version to new
 * paths and never touches an original; flipping {@code nibras.video.mode} to OFF returns to the legacy files.
 */
@RestController
@RequestMapping("/api/v1/admin/media/videos")
@PreAuthorize("hasRole('ADMIN')")
public class VideoAdminController {

    private final VideoStore store;
    private final VideoService service;
    private final VideoProperties props;
    private final NamedParameterJdbcTemplate jdbc;
    private final RabbitTemplate rabbit;
    private final VideoJobPublisher publisher;
    private final ObjectMapper mapper;
    private final AtomicBoolean backfillPaused = new AtomicBoolean(false);

    public VideoAdminController(VideoStore store, VideoService service, VideoProperties props, NamedParameterJdbcTemplate jdbc,
                                RabbitTemplate rabbit, VideoJobPublisher publisher, ObjectMapper mapper) {
        this.store = store; this.service = service; this.props = props; this.jdbc = jdbc; this.rabbit = rabbit; this.publisher = publisher; this.mapper = mapper;
    }

    @GetMapping("/stats")
    public Map<String, Object> stats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mode", props.getMode());
        m.put("rolloutPercent", props.getRolloutPercent());
        m.put("processingVersion", props.getProcessingVersion());
        m.put("configHash", props.configHash());
        m.put("maxUploadBytes", props.getLimits().getMaxUploadBytes());
        m.put("limitEnforced", props.getLimits().isEnforce());
        m.put("worker", props.getWorker().isEnabled());
        m.putAll(store.stats());
        return m;
    }

    @PostMapping("/{id}/reprocess")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> reprocess(@PathVariable UUID id) { return Map.of("id", id, "queued", service.reprocess(id)); }

    @PostMapping("/{id}/promote")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> promote(@PathVariable UUID id) { service.promote(id); return Map.of("id", id, "queued", true); }

    @PostMapping("/backfill/pause")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> pause() { backfillPaused.set(true); return Map.of("paused", true); }

    @PostMapping("/backfill/resume")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> resume() { backfillPaused.set(false); return Map.of("paused", false); }

    /**
     * Backfill: enroll the next {@code limit} existing READY videos (oldest first, by cursor) from their best existing MP4.
     * Throttled by {@code limit} per call and pausable. Legacy files above 30 MiB are NOT deleted and NOT refused — the size
     * rule applies to new uploads only (§15.2). Idempotent: a video that already has a row is skipped.
     */
    @PostMapping("/backfill")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> backfill(@RequestParam(defaultValue = "20") int limit, @RequestParam(required = false) String after) {
        if (props.off()) return Map.of("error", "VIDEO_PIPELINE_DISABLED", "message", "Set nibras.video.mode to SHADOW or ACTIVE first.");
        if (backfillPaused.get()) return Map.of("paused", true, "queued", 0, "next", after == null ? "" : after, "done", false);
        int n = Math.max(1, Math.min(limit, 200));
        OffsetDateTime cursor = after == null || after.isBlank() ? OffsetDateTime.now().minusYears(30) : OffsetDateTime.parse(after);
        List<Map<String, Object>> batch = jdbc.queryForList("""
                SELECT a.id, a.owner_id, a.mime, a.original_bytes, a.created_at,
                       (SELECT r.object_key FROM media_renditions r WHERE r.media_id = a.id
                         ORDER BY CASE r.label WHEN 'original' THEN 0 WHEN '1080p' THEN 1 WHEN '720p' THEN 2 WHEN '480p' THEN 3 ELSE 9 END LIMIT 1) AS src_key
                  FROM media_assets a
                 WHERE a.type IN ('VIDEO','FILM','VIDEO_CLIP') AND a.status = 'READY' AND a.created_at > :cursor
                   AND NOT EXISTS (SELECT 1 FROM media_videos v WHERE v.id = a.id)
                 ORDER BY a.created_at LIMIT :n
                """, new MapSqlParameterSource("cursor", cursor.toLocalDateTime()).addValue("n", n));
        int queued = 0;
        Object last = null;
        for (Map<String, Object> r : batch) {
            last = r.get("created_at");
            if (r.get("src_key") == null) continue;
            UUID id = (UUID) r.get("id");
            store.create(id, id, (UUID) r.get("owner_id"), "POST", null, "LEGACY_ASSET", (String) r.get("src_key"), null, null,
                    r.get("original_bytes") == null ? null : ((Number) r.get("original_bytes")).longValue(), (String) r.get("mime"),
                    props.getProcessingVersion(), props.configHash(), Status.UPLOADED);
            service.enqueue(id);
            queued++;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scanned", batch.size());
        out.put("queued", queued);
        out.put("next", last == null ? null : last.toString());
        out.put("done", batch.size() < n);
        return out;
    }

    /** Dead-letter replay: puts up to {@code max} parked jobs back on their lane queue (attempt counter reset). */
    @PostMapping("/dlq/replay")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> replay(@RequestParam(defaultValue = "50") int max) {
        int replayed = 0, skipped = 0;
        for (int i = 0; i < Math.min(max, 500); i++) {
            Message m = rabbit.receive(VideoQueueConfig.DLQ, 200);
            if (m == null) break;
            try {
                JsonNode n = mapper.readTree(m.getBody());
                String lane = n.path("lane").asText("ENHANCE").toUpperCase(Locale.ROOT);
                UUID id = UUID.fromString(n.path("videoId").asText());
                VideoRow row = store.find(id).orElse(null);
                if (row != null && row.status() != Status.REJECTED) {
                    store.requeueJob(id, Lane.valueOf(lane), n.path("processingVersion").asInt(row.processingVersion()), n.path("configHash").asText(row.configHash()), "replayed");
                    store.cas(id, EnumSet.of(Status.FAILED, Status.PARTIAL), Status.PROCESSING, null, null, 0);
                    publisher.send(new VideoJob(id, lane, row.processingVersion(), row.configHash(), 0), VideoQueueConfig.laneKey(lane), 0);
                    replayed++;
                } else skipped++;
            } catch (Exception e) {
                skipped++;
            }
        }
        return Map.of("replayed", replayed, "skipped", skipped);
    }
}
