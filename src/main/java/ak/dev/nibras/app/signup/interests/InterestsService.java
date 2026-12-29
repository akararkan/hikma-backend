package ak.dev.nibras.app.signup.interests;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.signup.data.SignupQueries;
import ak.dev.nibras.app.signup.rules.SignupRules;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Interests: 24 neutral topics, pick 3 to 10 (and optionally "less of"). Private feed preferences only. */
@Service
@RequiredArgsConstructor
public class InterestsService {

    private final NamedParameterJdbcTemplate jdbc;

    public record Topic(String id, int sortOrder) {}
    public record Mine(List<String> more, List<String> less) {}
    public record Saved(long saved, long removed) {}

    public List<Topic> topics() {
        List<Topic> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(SignupQueries.Q4_TOPICS, Map.of())) {
            out.add(new Topic((String) r.get("id"), ((Number) r.get("sort_order")).intValue()));
        }
        return out;
    }

    public Mine mine(UUID me) {
        List<String> more = new ArrayList<>(), less = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(SignupQueries.Q3_MY_INTERESTS, Map.of("me", me.toString()))) {
            ("less".equals(r.get("kind")) ? less : more).add((String) r.get("topic_id"));
        }
        return new Mine(more, less);
    }

    /** An empty "more" and "less" clears the choice (Settings). Otherwise the rules apply: 3 to 10 "more", at most 10 "less", no overlap. */
    public Saved save(UUID me, List<String> more, List<String> less) {
        List<String> m = more == null ? List.of() : more, l = less == null ? List.of() : less;
        if (!(m.isEmpty() && l.isEmpty())) {
            Set<String> catalog = new LinkedHashSet<>();
            topics().forEach(t -> catalog.add(t.id()));
            SignupRules.Result<SignupRules.Interests> r = SignupRules.validateInterests(m, l, catalog);
            if (!r.ok()) {
                throw new AppException("Please check the topics you picked.", HttpStatus.BAD_REQUEST, "INTERESTS_INVALID", null, Map.of("code", r.code()));
            }
        }
        Map<String, Object> row = jdbc.queryForMap(SignupQueries.C6_SAVE_INTERESTS,
                Map.of("me", me.toString(), "more", String.join(",", m), "less", String.join(",", l)));
        return new Saved(((Number) row.get("saved")).longValue(), ((Number) row.get("removed")).longValue());
    }
}
