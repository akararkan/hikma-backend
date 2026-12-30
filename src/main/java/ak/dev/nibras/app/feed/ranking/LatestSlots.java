package ak.dev.nibras.app.feed.ranking;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * The "latest" slots of For You (docs/feed-tabs/BACKEND.md): a fixed share of every page is the newest public posts,
 * chronological, whatever their score, so a new post with no engagement yet still appears. Pure functions, no I/O.
 */
final class LatestSlots {

    private LatestSlots() { }

    /** {@code ceil(limit × share)}; 0 when the share is off. */
    static int slots(int limit, double share) {
        return share <= 0 ? 0 : (int) Math.ceil(limit * Math.min(1.0, share));
    }

    /** The newest {@code slots} candidates, one per author, newest first. */
    static <T> List<T> pick(List<T> candidates, int slots, Function<T, Instant> time, Function<T, UUID> author) {
        if (slots <= 0 || candidates.isEmpty()) return List.of();
        List<T> sorted = new ArrayList<>(candidates);
        sorted.sort(Comparator.comparing(time, Comparator.nullsLast(Comparator.reverseOrder())));
        List<T> out = new ArrayList<>(slots);
        Set<UUID> authors = new HashSet<>();
        for (T c : sorted) {
            if (out.size() >= slots) break;
            UUID a = author.apply(c);
            if (a != null && !authors.add(a)) continue;          // one slot per author: a burst of posts is not a feed
            out.add(c);
        }
        return out;
    }

    /** Puts the latest picks back into the composed page at even spacing; the composed order is untouched. */
    static <T> List<T> weave(List<T> composed, List<T> latest) {
        if (latest.isEmpty()) return composed;
        int total = composed.size() + latest.size();
        int spacing = Math.max(2, total / (latest.size() + 1));
        List<T> out = new ArrayList<>(total);
        int ci = 0, li = 0;
        for (int pos = 0; pos < total; pos++) {
            boolean slot = li < latest.size() && ((pos + 1) % spacing == 0 || ci >= composed.size());
            out.add(slot ? latest.get(li++) : composed.get(ci++));
        }
        return out;
    }
}
