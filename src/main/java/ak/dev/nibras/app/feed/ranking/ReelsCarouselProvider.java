package ak.dev.nibras.app.feed.ranking;

import java.util.List;
import java.util.UUID;

/**
 * Supplies the "Reels unit" of the For You feed (spec §16: a carousel of 3–5 Reels, ~10% of the feed). Implemented by
 * the Reels engine; kept as an interface so the post feed never depends on how Reels are retrieved or ranked
 * (spec rule 5: the Reels engine is a separate pipeline sharing identity, eligibility and event infrastructure).
 */
public interface ReelsCarouselProvider {

    /** Eligible, ranked, privacy-safe Reel cards for this viewer; empty when none qualify. */
    List<?> carousel(UUID viewer, int count);
}
