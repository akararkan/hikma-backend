package ak.dev.nibras.app.user.service;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Who is verified. This is the server-side {@code verified} flag the clients show: an APPROVED verification
 * (table {@code scholar_verifications}, kept for its data) and nothing to do with a role — every member is a
 * USER now. One query for any number of people.
 */
@Component
public class VerifiedLookup {

    private final NamedParameterJdbcTemplate jdbc;

    public VerifiedLookup(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Set<UUID> verifiedAmong(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) return Set.of();
        try {
            return new HashSet<>(jdbc.queryForList(
                    "SELECT DISTINCT user_id FROM scholar_verifications WHERE status = 'APPROVED' AND user_id = ANY(:ids)",
                    new MapSqlParameterSource("ids", ids.stream().filter(java.util.Objects::nonNull).toArray(UUID[]::new)),
                    UUID.class));
        } catch (Exception e) {
            return Set.of();   // never break a profile because the flag could not be read
        }
    }

    public boolean isVerified(UUID id) {
        return id != null && verifiedAmong(java.util.List.of(id)).contains(id);
    }
}
