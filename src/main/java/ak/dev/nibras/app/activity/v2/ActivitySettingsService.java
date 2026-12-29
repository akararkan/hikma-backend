package ak.dev.nibras.app.activity.v2;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Pause and auto-delete (docs/activity/ACTIVITY_API.md, "GET /settings and PUT /settings").
 *
 * <p>The write path asks {@link #isHistoryPaused} on every view and search, so the setting is read through a 60 s
 * per-instance cache (evicted on PUT). Another instance may record for up to 60 s after a pause; the client also
 * stops sending. When the setting cannot be read, the write path treats history as paused: the user may have
 * paused, and a lost history row is the cheaper mistake.</p>
 */
@Slf4j
@Service
public class ActivitySettingsService {

    /** The only accepted auto-delete periods, in days (null = keep). */
    public static final Set<Integer> AUTO_DELETE_DAYS = Set.of(30, 90, 180, 365);

    private final ActivitySettingsStore store;
    private final ActivityRedisState redisState;
    private final Cache<UUID, ActivityDtos.Settings> cache = CacheBuilder.newBuilder()
            .maximumSize(100_000)
            .expireAfterWrite(Duration.ofSeconds(60))
            .build();

    public ActivitySettingsService(ActivitySettingsStore store, ActivityRedisState redisState) {
        this.store = store;
        this.redisState = redisState;
    }

    public ActivityDtos.Settings get(UUID userId) {
        ActivityDtos.Settings s = cache.getIfPresent(userId);
        if (s != null) return s;
        s = store.find(userId).orElse(ActivityDtos.Settings.DEFAULT);
        cache.put(userId, s);
        return s;
    }

    /** The write-path gate. Fails closed (paused) when the setting cannot be read. */
    public boolean isHistoryPaused(UUID userId) {
        if (userId == null) return false;
        try {
            return get(userId).historyPaused();
        } catch (RuntimeException e) {
            log.warn("[ACTIVITY] settings unreadable for {}, not recording history: {}", userId, e.getClass().getSimpleName());
            return true;
        }
    }

    /**
     * PUT semantics: a field that is present replaces the stored value, a missing field keeps it.
     * {@code autoDeleteDays} must be null, 30, 90, 180 or 365; {@code historyPaused} must be a boolean.
     */
    public ActivityDtos.Settings update(UUID userId, Map<String, Object> body) {
        ActivityDtos.Settings current = get(userId);
        ActivityDtos.Settings next = parse(current, body);
        store.upsert(userId, next.historyPaused(), next.autoDeleteDays());
        cache.invalidate(userId);
        redisState.evictCounts(userId);
        log.info("[ACTIVITY] settings updated for {} (paused={}, autoDeleteDays={})",
                userId, next.historyPaused(), next.autoDeleteDays());
        return next;
    }

    static ActivityDtos.Settings parse(ActivityDtos.Settings current, Map<String, Object> body) {
        if (body == null) return current;
        boolean paused = current.historyPaused();
        Integer days = current.autoDeleteDays();
        if (body.containsKey("historyPaused")) {
            Object v = body.get("historyPaused");
            if (!(v instanceof Boolean b)) throw ActivityErrors.invalidRange("historyPaused must be true or false.");
            paused = b;
        }
        if (body.containsKey("autoDeleteDays")) {
            Object v = body.get("autoDeleteDays");
            if (v == null) {
                days = null;
            } else if ((v instanceof Integer || v instanceof Long || v instanceof Short)
                    && AUTO_DELETE_DAYS.contains(((Number) v).intValue())
                    && ((Number) v).longValue() == ((Number) v).intValue()) {
                days = ((Number) v).intValue();
            } else {
                throw ActivityErrors.invalidRange("autoDeleteDays must be null, 30, 90, 180 or 365.");
            }
        }
        return new ActivityDtos.Settings(paused, days);
    }

    /** Account deletion and tests. */
    public void forget(UUID userId) {
        cache.invalidate(userId);
    }
}
