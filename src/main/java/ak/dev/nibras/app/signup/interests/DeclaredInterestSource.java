package ak.dev.nibras.app.signup.interests;

import ak.dev.nibras.app.signup.data.SignupQueries;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * What the person said they want to see (private; never shown on a profile). A feed source and a filter, nothing else.
 * Fails soft: when the lookup fails the feed simply has no declared candidates.
 */
@Component
@RequiredArgsConstructor
public class DeclaredInterestSource {

    private final NamedParameterJdbcTemplate jdbc;

    /** Newest posts and reels in topics the viewer picked, strictly older than {@code before} (null = now). */
    public List<UUID> postIds(UUID viewer, Instant before, int limit) {
        if (limit <= 0) return List.of();
        Instant cut = before == null ? Instant.now().plusSeconds(60) : before;
        return jdbc.queryForList(SignupQueries.Q1_DECLARED_POSTS, Map.of("me", viewer.toString(), "before", cut.toString(), "n", limit), UUID.class);
    }

    /** The same ids without anything in a topic the viewer asked for less of. */
    public List<UUID> withoutLess(UUID viewer, List<UUID> ids) {
        if (ids == null || ids.isEmpty()) return ids;
        String joined = ids.stream().map(UUID::toString).collect(Collectors.joining(","));
        return jdbc.queryForList(SignupQueries.Q2_WITHOUT_LESS, Map.of("me", viewer.toString(), "ids", joined), UUID.class);
    }
}
