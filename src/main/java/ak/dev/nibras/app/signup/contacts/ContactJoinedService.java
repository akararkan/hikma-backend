package ak.dev.nibras.app.signup.contacts;

import ak.dev.nibras.app.signup.data.SignupQueries;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** "Someone you know joined" (BRIEF C9): who had this person's number in their contacts and asked to be told. Reads only; the push is sent by the suggestions job. */
@Component
@RequiredArgsConstructor
public class ContactJoinedService {

    private final NamedParameterJdbcTemplate jdbc;

    public record Joiner(UUID id, LocalDateTime createdAt) {}

    public List<Joiner> recentJoiners(LocalDateTime since, int n) {
        List<Joiner> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(SignupQueries.K8_RECENT_JOINERS, Map.of("since", since.toString(), "n", n))) {
            Object at = r.get("created_at");
            out.add(new Joiner((UUID) r.get("id"), at instanceof java.sql.Timestamp t ? t.toLocalDateTime() : LocalDateTime.now()));
        }
        return out;
    }

    /** People to tell, newest stored contact first. */
    public List<UUID> whoToTell(UUID joiner, int n) {
        return jdbc.queryForList(SignupQueries.C9_WHO_TO_TELL, Map.of("new_user", joiner.toString(), "n", n), UUID.class);
    }
}
