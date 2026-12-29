package ak.dev.nibras.app.search.rank;

import java.util.*;

/**
 * Result composition (spec §7.7, §7.5): at most N results per creator within a page, near-duplicate suppression, and a
 * bounded share of new-content test-pool slots that never take the very first position. Pure and deterministic.
 */
public final class Diversifier {

    private Diversifier() { }

    /** Anything orderable: the ranker's scored items implement this. */
    public interface Item {
        UUID id();
        UUID author();
        String dupKey();
        double score();
        boolean testPool();
    }

    /**
     * @param ranked          items sorted by score, best first (ineligible items already removed)
     * @param pageSize        page length the per-creator cap applies within
     * @param perCreatorCap   max results per creator per page
     * @param testPoolShare   share of each page's slots that may go to test-pool items (0 disables)
     * @param protectFirst    keep a test-pool item out of position 1 (always true for head queries)
     */
    public static <T extends Item> List<T> compose(List<T> ranked, int pageSize, int perCreatorCap, double testPoolShare, boolean protectFirst) {
        // 1) near-duplicates: keep the best-scored copy of each fingerprint
        List<T> unique = new ArrayList<>();
        Set<String> seenDup = new HashSet<>();
        for (T t : ranked) {
            if (t.dupKey() != null && !seenDup.add(t.dupKey())) continue;
            unique.add(t);
        }
        List<T> normal = new ArrayList<>(), pool = new ArrayList<>();
        for (T t : unique) (t.testPool() && testPoolShare > 0 ? pool : normal).add(t);

        int poolPerPage = testPoolShare > 0 ? Math.max(1, (int) Math.floor(testPoolShare * pageSize)) : 0;
        List<T> out = new ArrayList<>(unique.size());
        Deque<T> remaining = new ArrayDeque<>(normal);
        Deque<T> poolQ = new ArrayDeque<>(pool);
        while (!remaining.isEmpty() || !poolQ.isEmpty()) {
            Map<UUID, Integer> authorCount = new HashMap<>();
            int slot = 0, poolUsed = 0;
            List<T> deferred = new ArrayList<>();
            while (slot < pageSize && (!remaining.isEmpty() || !poolQ.isEmpty())) {
                boolean poolSlot = poolUsed < poolPerPage && !poolQ.isEmpty() && slot >= (protectFirst ? 1 : 0)
                        && (slot + 1) % Math.max(2, pageSize / Math.max(1, poolPerPage)) == 0;
                T pick = null;
                if (poolSlot) pick = takeAllowed(poolQ, authorCount, perCreatorCap, deferred);
                if (pick != null) poolUsed++;
                else pick = takeAllowed(remaining, authorCount, perCreatorCap, deferred);
                if (pick == null) pick = takeAllowed(poolQ, authorCount, perCreatorCap, deferred);   // nothing normal left
                if (pick == null) {
                    // only over-cap items remain: relax the cap rather than lose results
                    pick = remaining.pollFirst();
                    if (pick == null) pick = poolQ.pollFirst();
                    if (pick == null) break;
                }
                authorCount.merge(pick.author(), 1, Integer::sum);
                out.add(pick);
                slot++;
            }
            // items skipped because their creator hit the cap go back to the front for the next page
            for (int i = deferred.size() - 1; i >= 0; i--) {
                T d = deferred.get(i);
                if (d.testPool() && testPoolShare > 0) poolQ.addFirst(d); else remaining.addFirst(d);
            }
        }
        return out;
    }

    private static <T extends Item> T takeAllowed(Deque<T> q, Map<UUID, Integer> authorCount, int cap, List<T> deferred) {
        Iterator<T> it = q.iterator();
        List<T> skipped = new ArrayList<>();
        T found = null;
        while (it.hasNext()) {
            T t = it.next();
            if (authorCount.getOrDefault(t.author(), 0) < cap) { found = t; it.remove(); break; }
            skipped.add(t);
            if (skipped.size() > 50) break;          // bounded look-ahead keeps this O(n) in practice
        }
        // skipped items keep their relative position: they stay in the deque (we did not remove them)
        return found;
    }
}
