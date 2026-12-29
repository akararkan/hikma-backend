package ak.dev.nibras.app.feed.reels;

import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Moderator view of the new-Reel test pools (spec §14.6): where every Reel is in the ramp, why one is held, and the
 * manual hold / release.
 */
@RestController
@RequestMapping("/api/v1/admin/reels/test-pools")
@RequiredArgsConstructor
@PreAuthorize("hasRole('ADMIN')")
public class AdminReelsController {

    private final ReelStore store;
    private final ReelTestPoolService pools;

    @GetMapping
    public List<ReelStore.PoolRow> list(@RequestParam(required = false) Integer stage,
                                        @RequestParam(required = false) Boolean held,
                                        @RequestParam(defaultValue = "100") int limit) {
        return store.list(stage, held, Math.max(1, Math.min(limit, 500)));
    }

    @PostMapping("/{reelId}/hold")
    public ResponseEntity<Map<String, Object>> hold(@PathVariable UUID reelId,
                                                    @RequestParam(required = false) String reason) {
        return pools.hold(reelId, reason) ? ResponseEntity.ok(Map.of("reelId", reelId, "held", true))
                                          : ResponseEntity.notFound().build();
    }

    @PostMapping("/{reelId}/release")
    public ResponseEntity<Map<String, Object>> release(@PathVariable UUID reelId) {
        return pools.release(reelId) ? ResponseEntity.ok(Map.of("reelId", reelId, "held", false))
                                     : ResponseEntity.notFound().build();
    }
}
