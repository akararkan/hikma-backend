package ak.dev.nibras.app.signup.contacts;

import ak.dev.nibras.app.signup.data.SignupQueries;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Feeds "People you may know" with people already in the viewer's stored contacts. Fails closed: an error means nobody is added. */
@Slf4j
@Component
@RequiredArgsConstructor
public class ContactCandidateSource {

    private final NamedParameterJdbcTemplate jdbc;

    public Set<UUID> candidates(UUID viewer, int limit) {
        try {
            return new LinkedHashSet<>(jdbc.queryForList(SignupQueries.K5_CONTACT_CANDIDATES, Map.of("me", viewer.toString(), "n", limit), UUID.class));
        } catch (RuntimeException ex) {
            log.debug("[CONTACTS] candidates skipped: {}", ex.getClass().getSimpleName());
            return Set.of();
        }
    }
}
