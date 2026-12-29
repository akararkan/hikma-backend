package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.feed.reels.ReelEngineService;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.translation.TranslationException;
import ak.dev.nibras.app.translation.TranslationProperties;
import ak.dev.nibras.app.translation.TranslationProvider;
import ak.dev.nibras.app.translation.TranslationProviders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Caption translation (spec §5.7 "Translate caption", P2). Only the caption of a reel the viewer may see is sent, and
 * only to the provider the owner configured; nothing is sent while the provider is {@code NONE} (501). Results are
 * cached per (reel, target, caption hash), so an edited caption is translated again and a repeat costs nothing.
 *
 * <p>Privacy: the caption is public content of a visible reel; no viewer data goes to the provider; neither the
 * caption nor the translation is logged.</p>
 */
@Service
public class ReelTranslationService {

    public static final Set<String> TARGETS = Set.of("ckb", "kmr", "ar", "en");

    public record Result(String text, String from, String to, String provider, boolean cached) { }

    private final ReelEngineService engine;
    private final PostByIdRepository posts;
    private final TranslationProviders providers;
    private final TranslationProperties props;
    private final RateLimiter rateLimiter;
    private final NamedParameterJdbcTemplate jdbc;

    public ReelTranslationService(ReelEngineService engine, PostByIdRepository posts, TranslationProviders providers,
                                  TranslationProperties props, RateLimiter rateLimiter, NamedParameterJdbcTemplate jdbc) {
        this.engine = engine; this.posts = posts; this.providers = providers; this.props = props;
        this.rateLimiter = rateLimiter; this.jdbc = jdbc;
    }

    public Result translate(UUID viewer, UUID reelId, String rawTo) {
        if (viewer == null) throw new ReelViewerException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "Sign in to continue.");
        String to = rawTo == null ? "" : rawTo.trim().toLowerCase(Locale.ROOT);
        TranslationProvider provider = providers.active().orElseThrow(() -> new ReelViewerException(HttpStatus.NOT_IMPLEMENTED,
                "TRANSLATION_UNAVAILABLE", "Caption translation isn't available yet."));
        if (!TARGETS.contains(to) || !provider.supports(to)) {
            throw new ReelViewerException(HttpStatus.UNPROCESSABLE_ENTITY, "TRANSLATION_LANGUAGE_UNSUPPORTED",
                    "Translation into this language isn't available.");
        }
        engine.single(viewer, reelId).orElseThrow(ReelViewerException::unavailable);
        PostByIdEntity post = posts.findById(reelId).orElseThrow(ReelViewerException::unavailable);
        String caption = post.getTextContent() == null ? "" : post.getTextContent().strip();
        if (caption.isEmpty()) throw new ReelViewerException(HttpStatus.UNPROCESSABLE_ENTITY, "TRANSLATION_EMPTY", "There is no caption to translate.");
        if (caption.length() > props.getMaxChars()) caption = caption.substring(0, props.getMaxChars());
        String hash = sha256(caption);

        List<Result> hit = jdbc.query("""
                SELECT text, source_lang, provider FROM reel_translations WHERE reel_id = :r AND target_lang = :t AND source_hash = :h
                """, new MapSqlParameterSource().addValue("r", reelId).addValue("t", to).addValue("h", hash),
                (rs, i) -> new Result(rs.getString("text"), rs.getString("source_lang"), null, rs.getString("provider"), true));
        if (!hit.isEmpty()) {
            Result h = hit.get(0);
            return new Result(h.text(), h.from(), to, h.provider(), true);
        }

        rateLimiter.check("reel-translate", viewer, Math.max(1, props.getPerUserPerMinute()), Duration.ofMinutes(1));
        TranslationProvider.Translation t;
        try {
            t = provider.translate(caption, to);
        } catch (TranslationException e) {
            throw switch (e.code()) {
                case "TRANSLATION_LANGUAGE_UNSUPPORTED" -> new ReelViewerException(HttpStatus.UNPROCESSABLE_ENTITY, e.code(),
                        "Translation into this language isn't available.");
                case "TRANSLATION_RATE_LIMITED" -> new ReelViewerException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
                        "Translation is busy. Try again in a moment.");
                default -> new ReelViewerException(HttpStatus.SERVICE_UNAVAILABLE, "TRANSLATION_FAILED",
                        "Translation failed. Try again later.");
            };
        }
        String src = t.detectedSource() == null ? null : t.detectedSource().length() > 8 ? t.detectedSource().substring(0, 8) : t.detectedSource();
        jdbc.update("""
                INSERT INTO reel_translations (reel_id, target_lang, source_hash, source_lang, provider, text)
                VALUES (:r, :t, :h, :s, :p, :x) ON CONFLICT DO NOTHING
                """, new MapSqlParameterSource().addValue("r", reelId).addValue("t", to).addValue("h", hash).addValue("s", src)
                .addValue("p", provider.name()).addValue("x", t.text()));
        return new Result(t.text(), src, to, provider.name(), false);
    }

    /** Called when a reel is deleted: cached translations go too. */
    public void forget(UUID reelId) {
        jdbc.update("DELETE FROM reel_translations WHERE reel_id = :r", new MapSqlParameterSource("r", reelId));
    }

    static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
}
