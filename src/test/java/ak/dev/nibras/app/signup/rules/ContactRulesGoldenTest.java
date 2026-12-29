package ak.dev.nibras.app.signup.rules;

import ak.dev.nibras.app.signup.rules.ContactRules.*;
import ak.dev.nibras.app.signup.rules.SignupRules.AgeGroup;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static ak.dev.nibras.app.signup.rules.GoldenSupport.intOrNull;
import static ak.dev.nibras.app.signup.rules.GoldenSupport.strings;
import static ak.dev.nibras.app.signup.rules.GoldenSupport.textOrNull;
import static org.assertj.core.api.Assertions.assertThat;

/** The contract with contacts.ts: the "contacts" section of golden.json, plus the HMAC vectors. */
class ContactRulesGoldenTest {

    private static JsonNode contacts;

    @BeforeAll
    static void load() throws Exception {
        contacts = GoldenSupport.golden().get("contacts");
    }

    @Test
    void enumeration() {
        JsonNode cases = contacts.get("enumeration");
        assertThat(cases).hasSize(5);
        for (JsonNode c : cases) {
            assertThat(ContactRules.looksLikeEnumeration(strings(c.get("numbers")))).as("count " + c.get("numbers").size()).isEqualTo(c.get("result").asBoolean());
        }
    }

    @Test
    void budgets() {
        JsonNode cases = contacts.get("budgets");
        assertThat(cases).hasSize(6);
        for (JsonNode c : cases) {
            JsonNode i = c.get("input");
            BudgetResult r = ContactRules.uploadBudget(new BudgetInput(i.get("accountAgeHours").asDouble(), i.get("uploadedLast24h").asLong(),
                    i.get("requested").asLong(), i.get("flaggedEnumeration").asBoolean()));
            assertThat(r.allowed()).as(i.toString()).isEqualTo(c.get("result").get("allowed").asLong());
            assertThat(r.why().wire()).as(i.toString()).isEqualTo(c.get("result").get("why").asText());
        }
    }

    static MatchCandidate candidate(JsonNode i) {
        return new MatchCandidate(i.get("isSelf").asBoolean(), i.get("suspended").asBoolean(), i.get("blockedEitherWay").asBoolean(),
                i.get("alreadyFollowing").asBoolean(), i.get("requestPending").asBoolean(), i.get("ageGroupMismatch").asBoolean(),
                Discoverability.fromWire(i.get("discoverability").asText()), i.get("candidateHasViewerNumber").asBoolean(), i.get("dismissed").asBoolean());
    }

    @Test
    void match() {
        JsonNode cases = contacts.get("match");
        assertThat(cases).hasSize(12);
        for (JsonNode c : cases) {
            MatchRefusal r = ContactRules.matchRefusal(candidate(c.get("input")));
            assertThat(r == null ? null : r.wire()).as(c.get("input").toString()).isEqualTo(textOrNull(c, "result"));
        }
    }

    @Test
    void discoverability() {
        JsonNode cases = contacts.get("discoverability");
        assertThat(cases).hasSize(4);
        for (JsonNode c : cases) {
            AgeGroup g = AgeGroup.valueOf(c.get("ageGroup").asText().toUpperCase());
            Discoverability d = ContactRules.defaultDiscoverability(g, Discoverability.fromWire(c.get("adultDefault").asText()));
            assertThat(d.wire()).as(c.toString()).isEqualTo(c.get("result").asText());
        }
        assertThat(ContactRules.defaultDiscoverability(AgeGroup.ADULT)).isEqualTo(Discoverability.EVERYONE);
    }

    private static List<StarterCandidate> cands(JsonNode arr) {
        List<StarterCandidate> out = new ArrayList<>();
        for (JsonNode n : arr) out.add(new StarterCandidate(n.get("id").asText()));
        return out;
    }

    @Test
    void starter() {
        JsonNode cases = contacts.get("starter");
        assertThat(cases).hasSize(4);
        for (JsonNode c : cases) {
            JsonNode i = c.get("input");
            Map<String, List<StarterCandidate>> byTopic = new LinkedHashMap<>();
            i.get("byTopic").fields().forEachRemaining(e -> byTopic.put(e.getKey(), cands(e.getValue())));
            Set<String> exclude = i.has("excludeIds") ? new HashSet<>(strings(i.get("excludeIds"))) : null;
            StarterInput in = new StarterInput(cands(i.get("contacts")), byTopic, strings(i.get("topicOrder")), cands(i.get("popular")), exclude,
                    intOrNull(i, "limit"), intOrNull(i, "maxContacts"), intOrNull(i, "minPopular"));
            List<StarterItem> actual = ContactRules.buildStarterFollowList(in);
            JsonNode expected = c.get("result");
            assertThat(actual).as("starter " + i.get("contacts").size()).hasSize(expected.size());
            for (int k = 0; k < expected.size(); k++) {
                assertThat(actual.get(k).id()).isEqualTo(expected.get(k).get("id").asText());
                assertThat(actual.get(k).source().wire()).isEqualTo(expected.get(k).get("source").asText());
                assertThat(actual.get(k).topic()).isEqualTo(textOrNull(expected.get(k), "topic"));
            }
        }
    }

    @Test
    void actions() {
        JsonNode cases = contacts.get("actions");
        assertThat(cases).hasSize(40);
        for (JsonNode c : cases) {
            String mode = textOrNull(c, "androidMode");
            ContactsPlanInput in = new ContactsPlanInput(Platform.fromWire(c.get("platform").asText()), PermissionStatus.fromWire(c.get("status").asText()),
                    c.get("explainerAccepted").asBoolean(), mode == null ? null : AndroidMode.fromWire(mode));
            assertThat(ContactRules.contactsAction(in).wire()).as(c.toString()).isEqualTo(c.get("result").asText());
        }
    }

    @Test
    void mask() {
        JsonNode cases = contacts.get("mask");
        assertThat(cases).hasSize(4);
        for (JsonNode c : cases) assertThat(ContactRules.maskPhone(c.get("input").asText())).as(c.get("input").asText()).isEqualTo(c.get("result").asText());
    }

    @Test
    void hmac() {
        JsonNode cases = contacts.get("hmac");
        assertThat(cases).hasSize(3);
        for (JsonNode c : cases) {
            assertThat(ContactRules.hmacNumberHex(c.get("e164").asText(), c.get("pepper").asText())).isEqualTo(c.get("hex").asText());
            byte[] bytes = ContactRules.hmacNumber(c.get("e164").asText(), c.get("pepper").asText());
            assertThat(bytes).hasSize(32);
            assertThat(java.util.HexFormat.of().formatHex(bytes)).isEqualTo(c.get("hex").asText());
        }
        // different pepper or number gives a different value
        assertThat(cases.get(0).get("hex").asText()).isNotEqualTo(cases.get(1).get("hex").asText()).isNotEqualTo(cases.get(2).get("hex").asText());
    }

    @Test
    void contactsSectionsAllCovered() {
        Set<String> keys = new HashSet<>();
        contacts.fieldNames().forEachRemaining(keys::add);
        assertThat(keys).containsExactlyInAnyOrder("enumeration", "budgets", "match", "discoverability", "starter", "actions", "mask", "hmac");
    }
}
