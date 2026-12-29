package ak.dev.nibras.app.guest.events;

import java.util.Collection;

/**
 * Asks the CDN to drop cached guest answers by surrogate key ({@code post:<id>}, {@code user:<id>}). The default bean does nothing; set
 * {@code app.guest.cdn.purge-url} (and optionally {@code app.guest.cdn.purge-token}) to enable the HTTP client of {@link CdnPurgeConfig}.
 *
 * <p>Keys per provider: Fastly and Cloudflare Enterprise honour {@code Surrogate-Key} (Cloudflare: map it to Cache-Tag in an edge rule).
 * Vercel's CDN purges by tag: the web project rewrites {@code Surrogate-Key} to the tag header it reads and the purge URL here calls its
 * invalidate-by-tag API. Until the CDN is chosen, the {@code s-maxage} of 30 or 60 seconds bounds the lag.</p>
 */
public interface CdnPurgeClient {

    /** Never throws. */
    void purge(Collection<String> surrogateKeys);
}
