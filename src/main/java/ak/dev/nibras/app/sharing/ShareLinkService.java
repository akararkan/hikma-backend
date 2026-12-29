package ak.dev.nibras.app.sharing;

import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Opaque, revocable short links (brief §12.1, §13.1). ONE active link per content item, so every copy returns the same
 * URL (stable and cache friendly). Tokens are random base62, never derived from an id, and carry no user id.
 */
@Service
@RequiredArgsConstructor
public class ShareLinkService {

    public record Link(UUID id, String token, ShareContentType type, UUID contentId, UUID createdBy, boolean revoked) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final ShareProperties props;

    /** Get or create the active link. {@code created} is true only for the call that inserted it. */
    public Result getOrCreate(ShareContentType type, UUID contentId, UUID creator) {
        Optional<Link> existing = findActive(type, contentId);
        if (existing.isPresent()) return new Result(existing.get(), false);
        for (int attempt = 0; attempt < 5; attempt++) {
            String token = ShareTokens.generate(props.getTokenLength(), new java.security.SecureRandom());
            try {
                jdbc.update("INSERT INTO share_links (id, token, content_type, content_id, created_by) VALUES (:id, :t, :ct, :cid, :by)",
                        Map.of("id", UUID.randomUUID(), "t", token, "ct", type.name(), "cid", contentId, "by", creator));
                return new Result(findActive(type, contentId).orElseThrow(), true);
            } catch (DuplicateKeyException collision) {
                // Either the token collided (retry with a new one) or another request just created the link (return it).
                Optional<Link> raced = findActive(type, contentId);
                if (raced.isPresent()) return new Result(raced.get(), false);
            }
        }
        throw new IllegalStateException("could not allocate a share token");
    }

    public record Result(Link link, boolean created) {}

    public Optional<Link> findActive(ShareContentType type, UUID contentId) {
        List<Link> rows = jdbc.query("SELECT * FROM share_links WHERE content_type = :t AND content_id = :c AND revoked_at IS NULL",
                Map.of("t", type.name(), "c", contentId), (rs, i) -> map(rs));
        return rows.stream().findFirst();
    }

    /** Resolve by token, including revoked links (callers distinguish 404 from 410). */
    public Optional<Link> findByToken(String token) {
        if (!ShareTokens.wellFormed(token)) return Optional.empty();
        return jdbc.query("SELECT * FROM share_links WHERE token = :t", Map.of("t", token), (rs, i) -> map(rs)).stream().findFirst();
    }

    /** Revoke every active link of an item (content deleted, hidden, made private, or sharing turned off). */
    public int revokeFor(ShareContentType type, UUID contentId) {
        return jdbc.update("UPDATE share_links SET revoked_at = LOCALTIMESTAMP WHERE content_type = :t AND content_id = :c AND revoked_at IS NULL",
                Map.of("t", type.name(), "c", contentId));
    }

    public String urlOf(Link link) {
        String path = link.type() == ShareContentType.REEL ? "/r/" : "/p/";
        return props.base() + path + link.token();
    }

    public String profileUrl(String username) { return props.base() + "/u/" + username; }

    public String tagUrl(String tag) { return props.base() + "/tags/" + java.net.URLEncoder.encode(tag, java.nio.charset.StandardCharsets.UTF_8); }

    private static Link map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Link(rs.getObject("id", UUID.class), rs.getString("token"), ShareContentType.valueOf(rs.getString("content_type")),
                rs.getObject("content_id", UUID.class), rs.getObject("created_by", UUID.class), rs.getTimestamp("revoked_at") != null);
    }
}
