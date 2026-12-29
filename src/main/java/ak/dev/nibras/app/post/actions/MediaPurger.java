package ak.dev.nibras.app.post.actions;

import java.util.Collection;

/**
 * Port for clearing the CDN copies of a purged post's files (docs/post-actions/PHASE1_BACKEND.md, "CDN gap").
 *
 * <p>The files themselves are removed through {@code MediaIngestService} (the media delete queue, dedup-safe). A CDN that has
 * already cached a rendition keeps serving it until its TTL unless it is told to drop it, and the platform has no per-object CDN
 * purge call today (the only CDN client purges guest HTML/JSON by surrogate key). This port is where one plugs in: implement it
 * as a bean with {@code @Primary} and the purge job will call it with every reference it removes. The default only counts.
 * An implementation that throws makes the purge retry on the next run.</p>
 */
public interface MediaPurger {

    /** @param mediaRefs the references removed for one post: {@code a:<assetId>} or {@code k:<storageKey>} */
    void purge(Collection<String> mediaRefs);
}
