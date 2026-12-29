package ak.dev.nibras.app.suggestions.rules;

import ak.dev.nibras.app.suggestions.rules.SuggestionRules.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * The contract with the TypeScript original: golden.json is written by packages/suggestions-core/src/golden.ts in
 * nibras-mobile. Same ids in the same order, same reasons, same eligibility and the same notification decisions.
 */
class SuggestionRulesGoldenTest {

    private static JsonNode golden;

    @BeforeAll
    static void load() throws Exception {
        try (InputStream in = SuggestionRulesGoldenTest.class.getResourceAsStream("/suggestions/golden.json")) {
            golden = new ObjectMapper().readTree(in);
        }
    }

    static Candidate candidate(JsonNode n) {
        return new Candidate(n.get("id").asText(),
                n.get("mutualCount").asInt(), n.get("inViewerContacts").asBoolean(), n.get("interactions28d").asInt(),
                n.get("followsViewer").asBoolean(), n.get("sameRegion").asBoolean(), n.get("sharedInterests").asInt(),
                n.get("followerCount").asLong(), n.get("accountAgeDays").asInt(), n.get("postsLast30d").asInt(),
                n.get("engagementRate").asDouble(), n.get("verified").asBoolean(), n.get("hasActiveStory").asBoolean(),
                n.get("reportCount30d").asInt(), n.get("hasAvatar").asBoolean(),
                n.get("isSelf").asBoolean(), n.get("blockedEitherWay").asBoolean(), n.get("alreadyFollowing").asBoolean(),
                n.get("requestPending").asBoolean(), n.get("suspended").asBoolean(), n.get("optedOut").asBoolean(),
                n.get("ageGroupMismatch").asBoolean(),
                n.get("dismissedAtMs").isNull() ? null : n.get("dismissedAtMs").asLong(),
                n.get("hiddenForever").asBoolean());
    }

    @Test
    void eligibility_matches() {
        long now = golden.get("nowMs").asLong();
        JsonNode pool = golden.get("lists").get(0).get("input");
        for (JsonNode e : golden.get("eligibility")) {
            JsonNode cand = null;
            for (JsonNode p : pool) if (p.get("id").asText().equals(e.get("id").asText())) cand = p;
            Ineligible why = SuggestionRules.ineligibleReason(candidate(cand), now, SuggestionRules.DEFAULT_POLICY);
            String expected = e.get("reason").isNull() ? null : e.get("reason").asText();
            assertThat(why == null ? null : why.key).as(e.get("id").asText()).isEqualTo(expected);
        }
    }

    @Test
    void lists_match_id_for_id() {
        long now = golden.get("nowMs").asLong();
        for (JsonNode list : golden.get("lists")) {
            JsonNode o = list.get("options");
            List<Candidate> input = new ArrayList<>();
            for (JsonNode n : list.get("input")) input.add(candidate(n));
            List<Suggestion> got = SuggestionRules.buildSuggestions(input,
                    new BuildOptions(o.get("limit").asInt(), o.get("famousEvery").asInt(), o.get("maxPerReason").asInt(), now));
            JsonNode want = list.get("result");
            assertThat(got).as(o.toString()).hasSize(want.size());
            for (int i = 0; i < want.size(); i++) {
                JsonNode w = want.get(i);
                Suggestion s = got.get(i);
                assertThat(s.id()).as("%s slot %d", o, i).isEqualTo(w.get("id").asText());
                assertThat(s.score()).isCloseTo(w.get("score").asDouble(), within(1e-9));
                assertThat(s.reason().key().key).isEqualTo(w.get("reason").get("key").asText());
                assertThat(s.reason().count()).isEqualTo(w.get("reason").has("count") ? w.get("reason").get("count").asInt() : null);
                assertThat(s.famous()).isEqualTo(w.get("famous").asBoolean());
                assertThat(s.hasActiveStory()).isEqualTo(w.get("hasActiveStory").asBoolean());
            }
        }
    }

    private static <V> Map<NotifKind, V> kinds(JsonNode obj, java.util.function.Function<JsonNode, V> f) {
        Map<NotifKind, V> m = new EnumMap<>(NotifKind.class);
        obj.fields().forEachRemaining(e -> m.put(NotifKind.fromKey(e.getKey()), f.apply(e.getValue())));
        return m;
    }

    @Test
    void notification_decisions_match() {
        for (JsonNode n : golden.get("notifications")) {
            JsonNode x = n.get("context");
            NotifContext ctx = new NotifContext(x.get("nowMs").asLong(), x.get("tzOffsetMinutes").asInt(),
                    x.get("quietStartHour").asInt(), x.get("quietEndHour").asInt(),
                    kinds(x.get("enabled"), JsonNode::asBoolean), x.get("appOpenNow").asBoolean(), x.get("sentLast24h").asInt(),
                    kinds(x.get("lastSentMs"), JsonNode::asLong), kinds(x.get("sentThisMonth"), JsonNode::asInt),
                    x.get("eventAgeMs").asLong());
            NotifDecision d = SuggestionRules.decideNotification(NotifKind.fromKey(n.get("kind").asText()), ctx);
            JsonNode want = n.get("decision");
            assertThat(d.action().name().toLowerCase()).as(n.toString()).isEqualTo(want.get("action").asText());
            if (want.has("why")) assertThat(d.why().name().toLowerCase()).isEqualTo(want.get("why").asText());
            if (want.has("untilMs")) assertThat(d.untilMs()).isEqualTo(want.get("untilMs").asLong());
        }
    }

    @Test
    void quiet_hours_match() {
        for (JsonNode q : golden.get("quiet")) {
            long t = q.get("nowMs").asLong();
            int tz = q.get("tz").asInt();
            assertThat(SuggestionRules.inQuietHours(t, tz, 22, 8)).isEqualTo(q.get("inQuiet").asBoolean());
            assertThat(SuggestionRules.quietEndsAt(t, tz, 8)).isEqualTo(q.get("endsAt").asLong());
        }
    }

    @Test
    void follow_bundles_match() {
        JsonNode g = golden.get("groups").get(0);
        FollowGroup got = SuggestionRules.groupFollowEvents(List.of(
                new FollowEvent("aso", 1000), new FollowEvent("hana", 900), new FollowEvent("ali", 800), new FollowEvent("ali", 700)), 600_000);
        List<String> actors = new ArrayList<>();
        g.get("actors").forEach(a -> actors.add(a.asText()));
        assertThat(got.actors()).isEqualTo(actors);
        assertThat(got.others()).isEqualTo(g.get("others").asInt());
    }
}
