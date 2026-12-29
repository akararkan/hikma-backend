package ak.dev.nibras.app.moderation.safety;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "Is this storage key currently unavailable because of moderation?" — consulted by the public media proxy
 * (spec rule: nothing unapproved is publicly reachable).
 *
 * <p><b>Zero impact unless enforcing.</b> When the layer is OFF / SHADOW / disabled this returns false without touching
 * the database, so the proxy's hot path is unchanged. That is also the rollback: switching the mode back releases
 * every hold at once (content defaults to hidden only while an enforcing mode is on).</p>
 *
 * <p>When enforcing, one primary-key lookup per asset is cached for a few seconds ({@code cache-ttl-ms}); local state
 * changes invalidate immediately. Keys that are not asset-scoped ({@code media/{uuid}/…}, {@code images/{uuid}/…}) are
 * never blocked. A row blocks when {@code enforcing} and the state is HELD or REJECTED, or PENDING on a surface that
 * requires the second opinion ({@code hold_required}).</p>
 *
 * <p>The proxy and the URL builders use this gate. A CDN host that serves the BUCKET directly is covered by the
 * quarantine vault (ak.dev.nibras.app.moderation.workflow.QuarantineVault), which moves an unapproved asset's objects out of
 * the CDN's reach — see docs/moderation/MODERATION_WORKFLOW.md §6a.</p>
 */
@Slf4j
@Service
public class MediaHoldService {

    /** Guest mode: tells the CDN and the guest projection that this changed (fire-and-forget, never throws). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.guest.events.GuestVisibilityChangedPublisher guestPurge;


    private static final Pattern ASSET_KEY = Pattern.compile("^(?:media|images)/([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})/");
    /** Same, but findable inside a full URL (proxy-relative, absolute, or CDN) rather than only at the start of a bucket key. */
    private static final Pattern ASSET_URL = Pattern.compile("(?:^|/)(?:media|images|videos)/([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})/");
    private static final int MAX_ENTRIES = 20_000;

    private final ShieldGemmaProperties props;
    private final MediaModerationStore store;
    private final long ttlMs;

    private record Cached(boolean blocked, long at) {}
    private final ConcurrentHashMap<UUID, Cached> cache = new ConcurrentHashMap<>();

    /** The quarantine workflow (optional — absent in unit tests that build this class by hand). */
    private ak.dev.nibras.app.moderation.workflow.WorkflowProperties workflow;
    private ak.dev.nibras.app.moderation.workflow.WorkflowStore workflowStore;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void attachWorkflow(ak.dev.nibras.app.moderation.workflow.WorkflowProperties props,
                        ak.dev.nibras.app.moderation.workflow.WorkflowStore store) {
        this.workflow = props;
        this.workflowStore = store;
    }

    private boolean wfEnforcing() { return workflow != null && workflow.getMode().enforcing(); }
    private boolean sgEnforcing() { return props.getMode().enforcing() && props.isEnabled(); }

    /** Is anything able to hide media right now? Cheap; the proxy's fast path when the answer is no. */
    public boolean anyEnforcing() { return sgEnforcing() || wfEnforcing(); }

    public MediaHoldService(ShieldGemmaProperties props, MediaModerationStore store,
                            @org.springframework.beans.factory.annotation.Value("${nibras.moderation.hold-cache-ttl-ms:5000}") long ttlMs) {
        this.props = props;
        this.store = store;
        this.ttlMs = ttlMs;
    }

    /** @return true when the key must be answered with 404 right now. Never throws: a lookup failure fails OPEN only for the hold check, because the row is the source of truth and the sweeper keeps retrying the scan. */
    public boolean isBlocked(String s3Key) {
        if (!anyEnforcing()) return false;
        Optional<UUID> id = assetOf(s3Key);
        if (id.isEmpty()) return false;
        return isAssetBlocked(id.get());
    }

    /**
     * Same answer, by asset id (hydrators and the post-publication gate ask this way).
     *
     * <p>Quarantine workflow in ENFORCE: an asset with NO row is private when it is newer than the grandfather cutoff
     * (fail closed — "no unscanned public files"); older ones are legacy and stay public.</p>
     */
    public boolean isAssetBlocked(UUID id) {
        if (!anyEnforcing() || id == null) return false;
        long now = System.currentTimeMillis();
        Cached c = cache.get(id);
        if (c != null && now - c.at < ttlMs) return c.blocked;
        boolean blocked;
        try {
            Optional<MediaModerationStore.BlockInfo> info = store.blockInfo(id);
            if (info.isPresent()) blocked = blocks(info.get());
            else blocked = wfEnforcing() && workflowStore.isNewUnenrolled(id, workflow.getGrandfatherBefore());
        } catch (Exception e) {
            // A database error here must not take media delivery down; the previous answer (if any) stands.
            log.warn("[SAFETY] hold lookup failed for {}: {}", id, e.getMessage());
            return c != null && c.blocked;
        }
        remember(id, blocked, now);
        return blocked;
    }

    /**
     * Bulk form for list hydration: ONE query for everything not cached. {@code createdAt} carries each asset's own creation
     * time so an asset without a row can be classified (legacy vs new) without another query.
     */
    public java.util.Set<UUID> blockedAmong(java.util.Map<UUID, java.time.LocalDateTime> createdAt) {
        java.util.Set<UUID> out = new java.util.HashSet<>();
        if (!anyEnforcing() || createdAt == null || createdAt.isEmpty()) return out;
        long now = System.currentTimeMillis();
        java.util.List<UUID> cold = new java.util.ArrayList<>();
        for (UUID id : createdAt.keySet()) {
            Cached c = cache.get(id);
            if (c != null && now - c.at < ttlMs) { if (c.blocked) out.add(id); } else cold.add(id);
        }
        if (cold.isEmpty()) return out;
        try {
            java.util.Map<UUID, MediaModerationStore.BlockInfo> infos = store.blockInfos(cold);
            java.time.Instant cutoff = workflow == null ? null : workflow.getGrandfatherBefore();
            for (UUID id : cold) {
                MediaModerationStore.BlockInfo bi = infos.get(id);
                boolean blocked;
                if (bi != null) blocked = blocks(bi);
                else blocked = wfEnforcing() && ak.dev.nibras.app.moderation.workflow.WorkflowStore.isNewerThan(createdAt.get(id), cutoff);
                remember(id, blocked, now);
                if (blocked) out.add(id);
            }
        } catch (Exception e) {
            log.warn("[SAFETY] bulk hold lookup failed for {} asset(s): {}", cold.size(), e.getMessage());
            for (UUID id : cold) { Cached c = cache.get(id); if (c != null && c.blocked) out.add(id); }
        }
        return out;
    }

    private void remember(UUID id, boolean blocked, long now) {
        if (cache.size() > MAX_ENTRIES) cache.clear();
        cache.put(id, new Cached(blocked, now));
    }

    static boolean blocks(MediaModerationStore.BlockInfo b) {
        if (!b.enforcing()) return false;
        return switch (b.state()) {
            case MediaModerationStore.HELD, MediaModerationStore.REJECTED -> true;
            case MediaModerationStore.PENDING -> b.holdRequired();
            default -> false;
        };
    }

    public void invalidate(UUID assetId) {
        cache.remove(assetId);
        // the asset's state changed (held, rejected, approved): guest mode re-checks the posts that show it
        ak.dev.nibras.app.guest.events.GuestPurge.asset(guestPurge, assetId);
    }

    /** The asset a stored URL points at ({@code /api/v1/media/media/{id}/…}, a CDN URL, a bare key), if it is asset-scoped. */
    public static Optional<UUID> assetOfUrl(String url) {
        if (url == null) return Optional.empty();
        Matcher m = ASSET_URL.matcher(url);
        return m.find() ? Optional.of(UUID.fromString(m.group(1))) : Optional.empty();
    }

    static Optional<UUID> assetOf(String key) {
        if (key == null) return Optional.empty();
        Matcher m = ASSET_KEY.matcher(key);
        return m.find() ? Optional.of(UUID.fromString(m.group(1))) : Optional.empty();
    }
}
