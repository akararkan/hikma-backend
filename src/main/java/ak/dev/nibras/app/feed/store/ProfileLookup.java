package ak.dev.nibras.app.feed.store;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static ak.dev.nibras.app.common.jdbc.Sql.uuids;

/** Bulk read of what a feed card shows about a person, plus whether their account is live. */
@Component
public class ProfileLookup {

    private final NamedParameterJdbcTemplate jdbc;

    public ProfileLookup(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record Profile(UUID id, String username, String displayName, String avatarUrl, String role,
                          boolean verified, boolean active, String language, String timezone) { }

    /** One query for any number of people; unknown ids are simply absent. */
    public Map<UUID, Profile> bulk(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) return Map.of();
        Map<UUID, Profile> out = new HashMap<>();
        Instant now = Instant.now();
        jdbc.query("""
                SELECT u.id, u.username, u.role, u.is_enabled, u.suspended_until, u.deleted_at,
                       u.preferred_language, u.timezone,
                       COALESCE(NULLIF(p.display_name, ''), TRIM(u.fname || ' ' || u.lname)) AS display_name,
                       COALESCE(p.avatar_thumb_url, p.avatar_url) AS avatar,
                       EXISTS (SELECT 1 FROM scholar_verifications v WHERE v.user_id = u.id AND v.status = 'APPROVED') AS verified
                  FROM users u LEFT JOIN user_profiles p ON p.user_id = u.id
                 WHERE u.id = ANY(:ids)
                """, new MapSqlParameterSource("ids", uuids(ids)), rs -> {
            Instant until = Db.inst(rs, "suspended_until");
            boolean active = rs.getBoolean("is_enabled") && Db.inst(rs, "deleted_at") == null
                    && (until == null || !until.isAfter(now));
            UUID id = Db.uuid(rs, "id");
            out.put(id, new Profile(id, rs.getString("username"), rs.getString("display_name"),
                    rs.getString("avatar"), rs.getString("role"), rs.getBoolean("verified"), active,
                    rs.getString("preferred_language"), rs.getString("timezone")));
        });
        return out;
    }

    public Profile one(UUID id) { return id == null ? null : bulk(java.util.List.of(id)).get(id); }
}
