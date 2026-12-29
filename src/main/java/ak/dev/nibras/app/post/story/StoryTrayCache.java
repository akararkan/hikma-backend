package ak.dev.nibras.app.post.story;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A few-seconds memo of each viewer's tray: the viewer opens the tray and then each person in quick succession, and the
 * playback payload needs the tray order. Anything that changes what that viewer should see (seen, mute, hide) invalidates it,
 * so the tray reflects seen state immediately.
 */
@Component
public class StoryTrayCache {
    private static final long TTL_NANOS = Duration.ofSeconds(5).toNanos();
    private static final int MAX = 5_000;

    private record Entry(StoryDtos.Tray tray, long at) { }

    private final Map<UUID, Entry> byViewer = new ConcurrentHashMap<>();

    public StoryDtos.Tray get(UUID viewer) {
        Entry e = byViewer.get(viewer);
        if (e == null) return null;
        if (System.nanoTime() - e.at() > TTL_NANOS) { byViewer.remove(viewer); return null; }
        return e.tray();
    }

    public void put(UUID viewer, StoryDtos.Tray tray) {
        if (byViewer.size() > MAX) byViewer.clear();
        byViewer.put(viewer, new Entry(tray, System.nanoTime()));
    }

    public void invalidate(UUID viewer) {
        if (viewer != null) byViewer.remove(viewer);
    }

    public void clear() { byViewer.clear(); }
}
