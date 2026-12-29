package ak.dev.nibras.app.signup.onboarding;

import ak.dev.nibras.app.signup.contacts.ContactCandidateSource;
import ak.dev.nibras.app.signup.data.SignupQueries;
import ak.dev.nibras.app.signup.rules.ContactRules;
import ak.dev.nibras.app.signup.rules.ContactRules.StarterCandidate;
import ak.dev.nibras.app.signup.rules.ContactRules.StarterItem;
import ak.dev.nibras.app.suggestions.api.SuggestionDtos;
import ak.dev.nibras.app.suggestions.service.AccountSuggestionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The "Follow accounts to start" list (BRIEF 4.7): contacts first (at most 12), then one account per picked topic in turn, then popular accounts
 * (at least 6 kept), 30 in total, no duplicates. Everyone goes through the same safety pass as "People you may know", and only people of the
 * viewer's own age group are listed. Any failing source simply contributes nobody.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StarterService {

    private final NamedParameterJdbcTemplate jdbc;
    private final ContactCandidateSource contacts;
    private final AccountSuggestionService suggestions;

    public record Entry(UUID userId, String source, String topic, SuggestionDtos.Account card) {}

    public List<Entry> list(UUID me) {
        String meS = me.toString();
        List<UUID> contactIds = new ArrayList<>(contacts.candidates(me, 24));
        List<String> topics = new ArrayList<>();
        try {
            for (Map<String, Object> r : jdbc.queryForList(SignupQueries.Q3_MY_INTERESTS, Map.of("me", meS))) {
                if ("more".equals(r.get("kind"))) topics.add((String) r.get("topic_id"));
            }
        } catch (RuntimeException e) { log.debug("[STARTER] topics skipped"); }
        Map<String, List<UUID>> byTopic = new LinkedHashMap<>();
        for (String t : topics) {
            try { byTopic.put(t, jdbc.queryForList(SignupQueries.Q6_TOPIC_AUTHORS, Map.of("me", meS, "topic", t, "n", 8), UUID.class)); }
            catch (RuntimeException e) { byTopic.put(t, List.of()); }
        }
        List<UUID> popular = List.of();
        try {
            List<UUID> raw = suggestions.popularIds(me, 40);
            popular = raw.isEmpty() ? raw : jdbc.queryForList(SignupQueries.Q7_SAME_AGE_GROUP,
                    Map.of("me", meS, "ids", raw.stream().map(UUID::toString).collect(Collectors.joining(","))), UUID.class);
        } catch (RuntimeException e) { log.debug("[STARTER] popular skipped"); }

        // One safety pass over everything that might be shown.
        LinkedHashSet<UUID> all = new LinkedHashSet<>(contactIds);
        byTopic.values().forEach(all::addAll);
        all.addAll(popular);
        all.remove(me);
        Map<UUID, SuggestionDtos.Account> cards = new HashMap<>();
        if (!all.isEmpty()) {
            try { for (SuggestionDtos.Account a : suggestions.starterCards(me, new ArrayList<>(all), new java.util.HashSet<>(contactIds))) cards.put(a.id(), a); }
            catch (RuntimeException e) { return List.of(); }           // fail closed
        }
        Map<String, List<StarterCandidate>> topicCands = new LinkedHashMap<>();
        byTopic.forEach((k, v) -> topicCands.put(k, v.stream().filter(cards::containsKey).map(u -> new StarterCandidate(u.toString())).toList()));
        List<StarterItem> items = ContactRules.buildStarterFollowList(new ContactRules.StarterInput(
                contactIds.stream().filter(cards::containsKey).map(u -> new StarterCandidate(u.toString())).toList(),
                topicCands, new ArrayList<>(topicCands.keySet()),
                popular.stream().filter(cards::containsKey).map(u -> new StarterCandidate(u.toString())).toList(), null, null, null, null));
        List<Entry> out = new ArrayList<>();
        for (StarterItem it : items) {
            UUID id = UUID.fromString(it.id());
            out.add(new Entry(id, it.source().wire(), it.topic(), cards.get(id)));
        }
        return out;
    }
}
