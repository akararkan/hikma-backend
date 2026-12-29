package ak.dev.nibras.app.media.image;

import ak.dev.nibras.app.media.image.ImageModel.Lane;
import ak.dev.nibras.app.media.image.ImageModel.Status;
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

/**
 * Operator surface of the image pipeline (spec §14.2, §16, runbook): health numbers, single re-run, batched backfill
 * by cursor, dead-letter replay. Everything here is reversible: backfill writes a NEW processing version to new paths
 * and never touches an original; flipping {@code nibras.images.mode} back to OFF returns to the legacy files.
 */
@RestController
@RequestMapping("/api/v1/admin/media/images")
@PreAuthorize("hasRole('ADMIN')")
public class ImageAdminController {

    private final ImageStore store;
    private final ImageOptimizationService service;
    private final ImageOptimizationProperties props;
    private final NamedParameterJdbcTemplate jdbc;
    private final RabbitTemplate rabbit;
    private final ImageJobPublisher publisher;
    private final ObjectMapper mapper;

    public ImageAdminController(ImageStore store, ImageOptimizationService service, ImageOptimizationProperties props,
                                NamedParameterJdbcTemplate jdbc, RabbitTemplate rabbit, ImageJobPublisher publisher, ObjectMapper mapper) {
        this.store = store; this.service = service; this.props = props; this.jdbc = jdbc; this.rabbit = rabbit;
        this.publisher = publisher; this.mapper = mapper;
    }

    /** Status counts, format mix, bytes — measured from the rows, never estimated. */
    @GetMapping("/stats")
    public Map<String, Object> stats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mode", props.getMode());
        m.put("rolloutPercent", props.getRolloutPercent());
        m.put("processingVersion", props.getProcessingVersion());
        m.put("configHash", props.configHash());
        m.put("byStatus", store.countByStatus());
        Map<String, Long> bytesByFormat = new LinkedHashMap<>();
        jdbc.query("""
                SELECT format, COUNT(*) n, COALESCE(SUM(size_bytes),0) b FROM media_image_variants
                 WHERE alias_of_variant_id IS NULL GROUP BY 1 ORDER BY 1
                """, rs -> { bytesByFormat.put(rs.getString("format") + " (" + rs.getLong("n") + " files)", rs.getLong("b")); });
        m.put("bytesByFormat", bytesByFormat);
        Long aliases = jdbc.queryForObject("SELECT COUNT(*) FROM media_image_variants WHERE alias_of_variant_id IS NOT NULL", new MapSqlParameterSource(), Long.class);
        Long noGain = jdbc.queryForObject("SELECT COUNT(*) FROM media_image_variants WHERE no_gain", new MapSqlParameterSource(), Long.class);
        m.put("aliasedVariants", aliases);
        m.put("noGainVariants", noGain);
        // Like for like where possible: bytes of the MEDIUM web variant vs the legacy 1080 feed rendition of the same asset.
        Map<String, Object> cmp = new LinkedHashMap<>();
        jdbc.query("""
                SELECT COUNT(*) n, COALESCE(SUM(r.bytes),0) legacy, COALESCE(SUM(v.size_bytes),0) optimized
                  FROM media_images i
                  JOIN media_renditions r ON r.media_id = i.id AND r.label IN ('jpeg_1080','jpeg_1280','jpeg_1440')
                  JOIN media_image_variants v ON v.image_id = i.id AND v.processing_version = i.processing_version
                       AND v.variant = 'LARGE' AND v.format = 'webp'
                 WHERE i.status IN ('READY','PARTIAL')
                """, rs -> {
            long legacy = rs.getLong("legacy"), opt = rs.getLong("optimized");
            cmp.put("images", rs.getLong("n"));
            cmp.put("legacyFeedJpegBytes", legacy);
            cmp.put("optimizedLargeWebpBytes", opt);
            cmp.put("savedPercent", legacy == 0 ? null : Math.round(1000.0 * (legacy - opt) / legacy) / 10.0);
        });
        m.put("legacyVsOptimized", cmp);
        return m;
    }

    @PostMapping("/{id}/reprocess")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> reprocess(@PathVariable UUID id) {
        return Map.of("id", id, "queued", service.reprocess(id));
    }

    /**
     * Backfill (§14.2): re-run the pipeline for the next {@code limit} existing images, newest first, by cursor.
     * Idempotent — an image already on the current version is skipped. Images whose original was never retained are
     * re-optimized from their best existing rendition (recorded as {@code source=LEGACY_RENDITION}); that is a lossy
     * source, so its savings are real but its ceiling is lower than a fresh upload's.
     */
    @PostMapping("/backfill")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> backfill(@RequestParam(defaultValue = "50") int limit, @RequestParam(required = false) String after) {
        if (props.off()) return Map.of("error", "IMAGE_PIPELINE_DISABLED", "message", "Set nibras.images.mode to SHADOW or ACTIVE first.");
        int n = Math.max(1, Math.min(limit, 500));
        OffsetDateTime cursor = after == null || after.isBlank() ? OffsetDateTime.now().plusMinutes(1) : OffsetDateTime.parse(after);
        List<Map<String, Object>> batch = jdbc.queryForList("""
                SELECT a.id, a.owner_id, a.mime, a.original_bytes, a.created_at,
                       (SELECT r.object_key FROM media_renditions r WHERE r.media_id = a.id
                         ORDER BY CASE r.label WHEN 'jpeg_1440' THEN 0 WHEN 'jpeg_1080' THEN 1 WHEN 'jpeg_1280' THEN 2 WHEN 'jpeg' THEN 3 ELSE 9 END,
                                  COALESCE(r.bytes,0) DESC LIMIT 1) AS src_key
                  FROM media_assets a
                 WHERE a.type = 'IMAGE' AND a.status = 'READY' AND a.created_at < :cursor
                   AND NOT EXISTS (SELECT 1 FROM media_images i WHERE i.id = a.id)
                 ORDER BY a.created_at DESC LIMIT :n
                """, new MapSqlParameterSource("cursor", cursor.toLocalDateTime()).addValue("n", n));
        int queued = 0;
        Object last = null;
        for (Map<String, Object> r : batch) {
            last = r.get("created_at");
            if (r.get("src_key") == null) continue;
            UUID id = (UUID) r.get("id");
            service.createLegacy(id, (UUID) r.get("owner_id"), (String) r.get("src_key"), (String) r.get("mime"),
                    r.get("original_bytes") == null ? null : ((Number) r.get("original_bytes")).longValue());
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

    /** Dead-letter replay: puts up to {@code max} parked jobs back on their lane queue. */
    @PostMapping("/dlq/replay")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> replay(@RequestParam(defaultValue = "50") int max) {
        int replayed = 0, skipped = 0;
        for (int i = 0; i < Math.min(max, 500); i++) {
            Message m = rabbit.receive(ImageQueueConfig.DLQ, 200);
            if (m == null) break;
            try {
                JsonNode n = mapper.readTree(m.getBody());
                Lane lane = "ENHANCE".equalsIgnoreCase(n.path("lane").asText()) ? Lane.ENHANCE : Lane.FAST;
                UUID id = UUID.fromString(n.path("imageId").asText());
                var row = store.find(id).orElse(null);
                if (row != null && row.status() != Status.REJECTED) {
                    store.requeueJob(id, lane, n.path("processingVersion").asInt(row.processingVersion()), n.path("configHash").asText(row.configHash()), "replayed");
                    store.cas(id, EnumSet.of(Status.FAILED, Status.PARTIAL), Status.PROCESSING, null, null, 0);
                }
                if (publisher.replayRaw(m.getBody(), lane)) replayed++; else skipped++;
            } catch (Exception e) {
                skipped++;
            }
        }
        return Map.of("replayed", replayed, "skipped", skipped);
    }
}
