package ak.dev.nibras.app.guest.web;

import ak.dev.nibras.app.guest.rules.GuestRules;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * In-process store using the Java port directly. Used (1) as the FALLBACK when Redis is unreachable (the caller passes no device key, so
 * the stricter no-id limit applies per instance) and (2) as the oracle in the tests.
 */
public class MemoryGuestBudgetStore implements GuestBudgetStore {

    private static final int MAX_KEYS = 50_000;
    private final Map<String, List<Long>> stamps = new HashMap<>();

    @Override
    public synchronized Decision decide(GuestRules.BudgetKind kind, String ipKey, String devKey, long nowMs) {
        if (stamps.size() > MAX_KEYS) stamps.clear();
        List<Long> ip = new ArrayList<>(stamps.getOrDefault(ipKey, List.of()));
        List<Long> dev = devKey == null ? null : new ArrayList<>(stamps.getOrDefault(devKey, List.of()));
        GuestRules.BudgetDecision d = GuestRules.decideGuestBudget(kind, ip, dev, nowMs);
        stamps.put(ipKey, new ArrayList<>(d.ipStamps()));
        if (devKey != null) stamps.put(devKey, new ArrayList<>(d.deviceStamps()));
        return new Decision(d.allowed(), d.retryAfterMs());
    }
}
