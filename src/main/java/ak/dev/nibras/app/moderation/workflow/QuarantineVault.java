package ak.dev.nibras.app.moderation.workflow;

import ak.dev.nibras.app.media.config.MediaProperties;
import ak.dev.nibras.app.research.service.S3StorageService;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Makes quarantine real when a CDN fronts the BUCKET directly.
 *
 * <p>The proxy and the URL builders already refuse an unapproved asset, but a bucket-fronting CDN host serves any key
 * it is asked for. So, while an asset is not approved, its public-prefix objects ({@code media/}, {@code images/},
 * {@code videos/}) are <b>moved under {@code quarantine/}</b> and moved back on approval. The CDN host must not route
 * {@code /quarantine/*}, {@code /originals/*} or {@code /raw/*} (a path rule on the CDN) — that is the one deployment
 * requirement, and it is the standard way to keep a private prefix private.</p>
 *
 * <ul>
 *   <li>{@link #seal} — copy then delete each object; re-lists afterwards and flags a leak if anything is left public.</li>
 *   <li>{@link #release} — the reverse, done <em>before</em> the approval is announced downstream.</li>
 *   <li>{@link #purge} — an asset deletion removes both locations.</li>
 *   <li>{@link #reconcile} — the sweeper's net: re-seals blocked assets (a rendition may be written after intake),
 *       and finishes a release that failed. Idempotent throughout; a lost step is repaired, never fatal.</li>
 * </ul>
 *
 * Active only when ENFORCE + a BUCKET-mode CDN + a storage backend that can copy ({@link #enabled()}); otherwise every
 * method is a cheap no-op, so PROXY mode and OFF/SHADOW behave exactly as before.
 */
@Slf4j
@Component
public class QuarantineVault {

    private static final int LIST_CAP = 10_000;

    private final S3StorageService storage;
    private final WorkflowProperties props;
    private final MediaProperties media;
    private final NamedParameterJdbcTemplate jdbc;
    private final MeterRegistry meters;

    public QuarantineVault(S3StorageService storage, WorkflowProperties props, MediaProperties media,
                           NamedParameterJdbcTemplate jdbc, MeterRegistry meters) {
        this.storage = storage; this.props = props; this.media = media; this.jdbc = jdbc; this.meters = meters;
    }

    /** Can the configured storage move objects? (Decides whether ENFORCE may start in BUCKET mode.) */
    public boolean supported() { return storage.supportsObjectMove(); }

    public boolean bucketMode() {
        var s = media.getServing();
        return "BUCKET".equalsIgnoreCase(s.getCdnMode()) && s.getCdnBase() != null && !s.getCdnBase().isBlank();
    }

    /** Whether sealing is in force right now. */
    public boolean enabled() { return props.getMode().enforcing() && bucketMode() && supported(); }

    /** @return objects moved, or -1 when the move failed (the sweeper retries) */
    public int seal(UUID assetId) {
        if (!enabled() || assetId == null) return 0;
        try {
            int moved = 0;
            for (String prefix : QuarantineKeys.publicPrefixesOf(assetId)) {
                for (S3StorageService.StoredObject o : storage.list(prefix, LIST_CAP)) {
                    storage.copyObject(o.key(), QuarantineKeys.toSealed(o.key()));
                    storage.delete(o.key());
                    moved++;
                }
            }
            int leaked = 0;
            for (String prefix : QuarantineKeys.publicPrefixesOf(assetId)) leaked += storage.list(prefix, LIST_CAP).size();
            if (leaked > 0) {
                meters.counter("moderation.vault.leak").increment();
                log.error("[VAULT] {} object(s) of unapproved asset {} are STILL under a public prefix after sealing", leaked, assetId);
                mark(assetId, true, "LEAK:" + leaked);
                return -1;
            }
            mark(assetId, true, null);
            if (moved > 0) meters.counter("moderation.vault.sealed").increment(moved);
            return moved;
        } catch (Exception e) {
            meters.counter("moderation.vault.error", "op", "seal").increment();
            log.warn("[VAULT] seal of {} failed (sweeper will retry): {}", assetId, e.getMessage());
            safeMark(assetId, true, "SEAL:" + e.getMessage());
            return -1;
        }
    }

    /** @return objects restored, or -1 on failure (the sweeper finishes it) */
    public int release(UUID assetId) {
        if (assetId == null || !supported()) return 0;
        if (!props.getMode().active()) return 0;
        try {
            int moved = 0;
            for (String prefix : QuarantineKeys.publicPrefixesOf(assetId)) {
                for (S3StorageService.StoredObject o : storage.list(QuarantineKeys.PREFIX + prefix, LIST_CAP)) {
                    storage.copyObject(o.key(), QuarantineKeys.toPublic(o.key()));
                    storage.delete(o.key());
                    moved++;
                }
            }
            mark(assetId, false, null);
            if (moved > 0) meters.counter("moderation.vault.released").increment(moved);
            return moved;
        } catch (Exception e) {
            meters.counter("moderation.vault.error", "op", "release").increment();
            log.warn("[VAULT] release of {} failed (sweeper will retry): {}", assetId, e.getMessage());
            safeMark(assetId, true, "RELEASE:" + e.getMessage());
            return -1;
        }
    }

    /** Asset deletion: nothing may linger in either location. Best-effort. */
    public void purge(UUID assetId) {
        if (assetId == null || !supported()) return;
        try {
            for (String prefix : QuarantineKeys.publicPrefixesOf(assetId)) {
                for (S3StorageService.StoredObject o : storage.list(QuarantineKeys.PREFIX + prefix, LIST_CAP)) storage.delete(o.key());
            }
            jdbc.update("DELETE FROM moderation_vault WHERE asset_id = :a", Map.of("a", assetId));
        } catch (Exception e) {
            log.debug("[VAULT] purge of {} skipped: {}", assetId, e.getMessage());
        }
    }

    /**
     * The sweeper's pass. (a) assets that were approved but whose release did not finish; (b) workflow assets that are
     * not approved and were not (re-)sealed recently, for two days after upload — late-written renditions land here.
     *
     * @return assets touched
     */
    public int reconcile(int limit) {
        if (!enabled()) return 0;
        int n = 0;
        List<UUID> stuck = jdbc.query("""
                SELECT v.asset_id FROM moderation_vault v JOIN media_moderation m ON m.asset_id = v.asset_id
                 WHERE v.sealed AND m.state = 'APPROVED' ORDER BY v.updated_at LIMIT :l""", Map.of("l", limit),
                (rs, i) -> rs.getObject(1, UUID.class));
        for (UUID id : stuck) { release(id); n++; }
        List<UUID> blocked = jdbc.query("""
                SELECT m.asset_id FROM media_moderation m LEFT JOIN moderation_vault v ON v.asset_id = m.asset_id
                 WHERE m.workflow AND m.state <> 'APPROVED' AND m.created_at > now() - interval '2 days'
                   AND (v.asset_id IS NULL OR v.last_error IS NOT NULL OR v.updated_at < now() - interval '10 minutes')
                 ORDER BY m.created_at LIMIT :l""", Map.of("l", limit), (rs, i) -> rs.getObject(1, UUID.class));
        for (UUID id : blocked) { seal(id); n++; }
        return n;
    }

    private void mark(UUID assetId, boolean sealed, String error) {
        jdbc.update("""
                INSERT INTO moderation_vault (asset_id, sealed, sealed_at, released_at, last_error, updated_at)
                VALUES (:a, :s, CASE WHEN :s THEN now() END, CASE WHEN :s THEN NULL ELSE now() END, :e, now())
                ON CONFLICT (asset_id) DO UPDATE SET sealed = :s,
                  sealed_at = CASE WHEN :s THEN COALESCE(moderation_vault.sealed_at, now()) ELSE moderation_vault.sealed_at END,
                  released_at = CASE WHEN :s THEN moderation_vault.released_at ELSE now() END,
                  last_error = :e, updated_at = now()""",
                new org.springframework.jdbc.core.namedparam.MapSqlParameterSource().addValue("a", assetId).addValue("s", sealed).addValue("e", error));
    }

    private void safeMark(UUID assetId, boolean sealed, String error) {
        try { mark(assetId, sealed, error); } catch (Exception ignored) { /* bookkeeping only */ }
    }
}
