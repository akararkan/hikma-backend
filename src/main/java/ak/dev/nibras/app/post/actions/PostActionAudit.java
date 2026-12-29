package ak.dev.nibras.app.post.actions;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.UUID;

/**
 * One row per edit / delete / restore / purge of a post ({@code post_action_audit}, Liquibase 048): post id, user id, action,
 * the NAMES of the fields that changed, time. No text is ever stored or logged here. Best-effort: audit trouble never fails the
 * action, and the failure log carries the post id and the error class only.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PostActionAudit {

    public static final String EDIT = "EDIT";
    public static final String DELETE = "DELETE";
    public static final String RESTORE = "RESTORE";
    public static final String PURGE = "PURGE";

    private final NamedParameterJdbcTemplate jdbc;

    public void record(UUID postId, UUID userId, String action, Collection<String> fieldNames) {
        try {
            String names = fieldNames == null || fieldNames.isEmpty() ? null : String.join(",", fieldNames);
            jdbc.update("INSERT INTO post_action_audit (post_id, user_id, action, fields) "
                            + "VALUES (:p, :u, :a, string_to_array(CAST(:f AS text), ','))",
                    new MapSqlParameterSource("p", postId).addValue("u", userId).addValue("a", action).addValue("f", names));
        } catch (Exception e) {
            log.warn("[POST-AUDIT] {} of {} not recorded ({})", action, postId, e.getClass().getSimpleName());
        }
    }
}
