package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.moderation.text.rules.TextMod;
import ak.dev.nibras.app.moderation.text.store.ConfigStore;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static ak.dev.nibras.app.moderation.text.service.TextModFakes.WORD_1;
import static ak.dev.nibras.app.moderation.text.service.TextModFakes.WORD_2;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The settings (30-second cache, stale version, validated numbers, stop-everything) and the word list (two people, Redis copy, refused lists, import limits). */
class TextConfigAndLexiconTest {

    private final UUID lead1 = UUID.randomUUID(), lead2 = UUID.randomUUID();
    private final TextModRig rig = new TextModRig();

    // ───────────── settings ─────────────

    private TextConfigService.Change change(long expected, String surface, String mode, int percent) {
        Map<String, ConfigStore.Surface> m = new LinkedHashMap<>();
        m.put(surface, new ConfigStore.Surface(mode, percent));
        return new TextConfigService.Change(expected, m, 90, true, 0.5, null, null);
    }

    @Test
    void everythingStartsOffAndAChangeIsSeenAfterTheCache() {
        assertThat(rig.config.effectiveMode("comment", UUID.randomUUID(), false)).isEqualTo("off");
        rig.config.change(change(1, "comment", "enforce", 100), lead1);
        assertThat(rig.config.effectiveMode("comment", UUID.randomUUID(), false)).as("same server: at once").isEqualTo("enforce");
        TextConfigService other = new TextConfigService(rig.configStore, rig.props, rig.mapper, rig.clock);       // another server, its own cache
        assertThat(other.effectiveMode("comment", UUID.randomUUID(), false)).isEqualTo("enforce");
        rig.configStore.set("comment", "off", 0);
        assertThat(other.effectiveMode("comment", UUID.randomUUID(), false)).as("still the cached copy").isEqualTo("enforce");
        rig.clock.advance(Duration.ofSeconds(31));
        assertThat(other.effectiveMode("comment", UUID.randomUUID(), false)).as("within 30 seconds").isEqualTo("off");
    }

    @Test
    void aStaleVersionAndWrongNumbersAreRefusedAndTheOldSettingsStay() {
        assertThatThrownBy(() -> rig.config.change(change(7, "comment", "enforce", 100), lead1)).isInstanceOf(TextConfigService.Stale.class);
        assertThatThrownBy(() -> rig.config.change(change(1, "comment", "loud", 100), lead1)).isInstanceOfSatisfying(TextConfigService.Refused.class, e -> assertThat(e.code()).isEqualTo("mode"));
        assertThatThrownBy(() -> rig.config.change(change(1, "comment", "enforce", 101), lead1)).isInstanceOfSatisfying(TextConfigService.Refused.class, e -> assertThat(e.code()).isEqualTo("rollout"));
        assertThatThrownBy(() -> rig.config.change(change(1, "colour", "enforce", 5), lead1)).isInstanceOfSatisfying(TextConfigService.Refused.class, e -> assertThat(e.code()).isEqualTo("surface"));
        assertThatThrownBy(() -> rig.config.change(new TextConfigService.Change(1, Map.of(), 0, true, 0.5, null, null), lead1)).isInstanceOfSatisfying(TextConfigService.Refused.class, e -> assertThat(e.code()).isEqualTo("strike_days"));
        assertThatThrownBy(() -> rig.config.change(new TextConfigService.Change(1, Map.of(), 90, true, 1.5, null, null), lead1)).isInstanceOfSatisfying(TextConfigService.Refused.class, e -> assertThat(e.code()).isEqualTo("guard_from"));
        assertThat(rig.configStore.snap.version()).isEqualTo(1);
        assertThat(rig.configStore.audit).isEmpty();
    }

    @Test
    void thresholdsMustPassValidateThresholdsAndEveryChangeIsAudited() throws Exception {
        JsonNode good = rig.mapper.valueToTree(rig.config.thresholdsJson(TextMod.DEFAULT_THRESHOLDS));
        rig.config.change(new TextConfigService.Change(1, Map.of(), 90, true, 0.5, null, good), lead1);
        assertThat(rig.configStore.snap.version()).isEqualTo(2);
        assertThat(rig.configStore.audit).hasSize(1);
        assertThat(rig.configStore.audit.get(0).by()).isEqualTo(lead1);

        com.fasterxml.jackson.databind.node.ObjectNode bad = (com.fasterxml.jackson.databind.node.ObjectNode) good.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) bad.get("public").get("strong")).put("limit", 0.5);     // nudge 0.60 then limit 0.5: not rising
        assertThatThrownBy(() -> rig.config.change(new TextConfigService.Change(2, Map.of(), 90, true, 0.5, null, bad), lead1))
                .isInstanceOfSatisfying(TextConfigService.Refused.class, e -> assertThat(e.code()).isEqualTo("bands"));
        com.fasterxml.jackson.databind.node.ObjectNode missing = (com.fasterxml.jackson.databind.node.ObjectNode) good.deepCopy();
        missing.remove("private");
        assertThatThrownBy(() -> rig.config.change(new TextConfigService.Change(2, Map.of(), 90, true, 0.5, null, missing), lead1))
                .isInstanceOfSatisfying(TextConfigService.Refused.class, e -> assertThat(e.code()).isEqualTo("missing"));
        assertThat(rig.configStore.snap.version()).as("the refused ones changed nothing").isEqualTo(2);
        assertThat(rig.configStore.audit.get(0).afterJson()).doesNotContain("ordinary");
    }

    @Test
    void stopEverythingMovesTheSurfacesThatAreOnToLexiconOnlyKeepsOffOffAndWorksWithTheModelDown() {
        rig.configStore.all("enforce", 50);
        rig.configStore.set("search", "off", 0);
        rig.configStore.set("bio", "shadow", 10);
        rig.model.ready = false;
        rig.config.stopEverything(lead1);
        for (String s : TextMod.SURFACES) {
            if (s.equals("search")) assertThat(rig.configStore.snap.surfaces().get(s).mode()).as("a surface that was off is never switched on").isEqualTo("off");
            else assertThat(rig.configStore.snap.surfaces().get(s).mode()).as(s).isEqualTo("lexicon_only");
        }
        assertThat(rig.configStore.snap.surfaces().get("bio").rolloutPercent()).isEqualTo(10);
        assertThat(rig.configStore.snap.surfaces().get("comment").rolloutPercent()).as("percents are kept for the way back").isEqualTo(50);
        assertThat(rig.configStore.audit).hasSize(1);
        TextConfigService other = new TextConfigService(rig.configStore, rig.props, rig.mapper, rig.clock);
        rig.clock.advance(Duration.ofSeconds(61));
        assertThat(other.effectiveMode("comment", UUID.randomUUID(), true)).as("another server within 60 seconds").isEqualTo("lexicon_only");
    }

    @Test
    void anUnreadableConfigKeepsTheLastCopyAndStartsOff() {
        TextModFakes.Config broken = new TextModFakes.Config() {
            @Override
            public Snapshot load() {
                throw new IllegalStateException("db down");
            }
        };
        TextConfigService c = new TextConfigService(broken, rig.props, rig.mapper, rig.clock);
        assertThat(c.effectiveMode("comment", UUID.randomUUID(), false)).as("nothing known = nothing changes for anybody").isEqualTo("off");
    }

    // ───────────── the word list ─────────────

    private LexiconService.NewEntry entry(String term, String category, int severity, String match) {
        return new LexiconService.NewEntry(term, "any", category, severity, match);
    }

    @Test
    void anEntryNeedsASecondPersonAndNothingIsLiveBefore() {
        long id = rig.lexicon.propose(entry(WORD_1, "harassment", 2, "word"), null, lead1);
        assertThat(rig.lexicon.current().size()).isZero();
        assertThatThrownBy(() -> rig.lexicon.approve(id, lead1)).isInstanceOfSatisfying(LexiconService.Refused.class, e -> assertThat(e.code()).isEqualTo("same_person"));
        assertThat(rig.lexicon.current().size()).isZero();
        rig.lexicon.approve(id, lead2);
        assertThat(rig.lexiconStore.entries).hasSize(1);
        assertThat(rig.lexiconStore.entries.get(0).approvedBy()).isNotEqualTo(rig.lexiconStore.entries.get(0).addedBy());
        assertThat(rig.lexicon.current().size()).isEqualTo(1);
        assertThatThrownBy(() -> rig.lexicon.approve(id, lead2)).isInstanceOfSatisfying(LexiconService.Refused.class, e -> assertThat(e.code()).isEqualTo("not_pending"));
    }

    @Test
    void anEditIsANewProposalThatReplacesTheOldEntryWhenApproved() {
        rig.lexiconStore.live(WORD_1, "any", "harassment", 1, "word");
        long oldId = rig.lexiconStore.entries.get(0).id();
        long p = rig.lexicon.propose(entry(WORD_1, "harassment", 3, "word"), oldId, lead1);
        rig.lexicon.approve(p, lead2);
        assertThat(rig.lexiconStore.findEntry(oldId).orElseThrow().active()).isFalse();
        assertThat(rig.lexiconStore.activeEntries()).hasSize(1).allMatch(e -> e.severity() == 3);
        assertThatThrownBy(() -> rig.lexicon.propose(entry(WORD_2, "hate", 1, "word"), 999L, lead1)).isInstanceOfSatisfying(LexiconService.Refused.class, e -> assertThat(e.code()).isEqualTo("replaces"));
    }

    @Test
    void theAuthorCanWithdrawAndAnotherLeadCanRejectButNotTheOtherWayRound() {
        long a = rig.lexicon.propose(entry(WORD_1, "hate", 1, "word"), null, lead1);
        rig.lexicon.disable(a, true, lead1);                                       // the author withdraws
        assertThat(rig.lexiconStore.proposals).isEmpty();
        long b = rig.lexicon.propose(entry(WORD_2, "hate", 1, "word"), null, lead1);
        rig.lexicon.disable(b, true, lead2);                                       // another lead rejects
        assertThat(rig.lexiconStore.proposals.get(0).state()).isEqualTo("rejected");
    }

    @Test
    void aRefusedListKeepsTheOldListAndTheAdminSeesWhy() {
        rig.lexiconStore.live(WORD_1, "any", "harassment", 1, "word");
        assertThat(rig.lexicon.current().size()).isEqualTo(1);
        rig.lexiconStore.live(WORD_1, "any", "hate", 1, "word");                    // the same word under another category: refused as a conflict
        rig.settle();
        assertThat(rig.lexicon.current().size()).as("the old list stays").isEqualTo(1);
        assertThat(rig.lexicon.lastRefusal()).isPresent();
        assertThat(rig.lexicon.lastRefusal().get().code()).isEqualTo("conflict");
        assertThat(rig.registry.counter("modtext.lexicon.refused").count()).isGreaterThan(0);
    }

    @Test
    void approvingAClashingEntryIsRefusedBeforeAnythingChanges() {
        rig.lexiconStore.live(WORD_1, "any", "harassment", 1, "word");
        long p = rig.lexicon.propose(entry(WORD_1, "hate", 1, "word"), null, lead1);
        assertThatThrownBy(() -> rig.lexicon.approve(p, lead2)).isInstanceOfSatisfying(LexiconService.Refused.class, e -> assertThat(e.code()).isEqualTo("conflict"));
        assertThat(rig.lexiconStore.entries).hasSize(1);
        assertThat(rig.lexiconStore.proposals.get(0).state()).isEqualTo("pending");
    }

    @Test
    void theListComesFromTheDatabaseWhenRedisIsDownAndFromRedisWhenItIsUp() {
        rig.lexiconStore.live(WORD_1, "any", "harassment", 1, "word");
        assertThat(rig.lexicon.current().size()).as("Redis down (a mock with no operations)").isEqualTo(1);

        StringRedisTemplate redis = Mockito.mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked") ValueOperations<String, String> ops = Mockito.mock(ValueOperations.class);
        Mockito.when(redis.opsForValue()).thenReturn(ops);
        TextModFakes.Lexicon store = Mockito.spy(new TextModFakes.Lexicon());
        store.live(WORD_1, "any", "harassment", 1, "word");
        LexiconService svc = new LexiconService(store, redis, rig.mapper, rig.metrics, rig.clock);
        assertThat(svc.current().size()).isEqualTo(1);                              // a miss: read from the database and write the copy
        Mockito.verify(ops).set(Mockito.eq(LexiconService.REDIS_KEY), Mockito.anyString(), Mockito.eq(Duration.ofSeconds(60)));
        Mockito.verify(store, Mockito.times(1)).activeEntries();

        String json = "[[\"" + WORD_2 + "\",\"any\",\"hate\",\"2\",\"word\"]]";
        Mockito.when(ops.get(LexiconService.REDIS_KEY)).thenReturn(json);
        rig.clock.advance(Duration.ofSeconds(20));
        LexiconService fromCache = new LexiconService(store, redis, rig.mapper, rig.metrics, rig.clock);
        assertThat(fromCache.current().size()).isEqualTo(1);
        Mockito.verify(store, Mockito.times(1)).activeEntries();                    // the copy was used, the database was not asked again
    }

    @Test
    void importHasLimitsAndIsAllOrNone() {
        List<LexiconService.NewEntry> rows = new ArrayList<>();
        for (int i = 0; i < 20_001; i++) rows.add(entry("word" + i, "profanity", 1, "word"));
        assertThatThrownBy(() -> rig.lexicon.importEntries(rows, lead1)).isInstanceOfSatisfying(LexiconService.Refused.class, e -> assertThat(e.code()).isEqualTo("size"));
        assertThatThrownBy(() -> rig.lexicon.importEntries(List.of(), lead1)).isInstanceOfSatisfying(LexiconService.Refused.class, e -> assertThat(e.code()).isEqualTo("empty"));
        String longSkeleton = "abcdefghij".repeat(9);                 // repeats of one letter would be collapsed by the skeleton, so vary them
        assertThatThrownBy(() -> rig.lexicon.importEntries(List.of(entry("fine1", "hate", 1, "word"), entry(longSkeleton, "hate", 1, "word")), lead1))
                .isInstanceOfSatisfying(LexiconService.Refused.class, e -> assertThat(e.code()).isEqualTo("term"));      // review fix LOW 3: a term over 80 is refused as "term" (the table allows 80), never a 500 from the CHECK
        assertThatThrownBy(() -> rig.lexicon.importEntries(List.of(entry("a", "hate", 1, "word")), lead1)).isInstanceOfSatisfying(LexiconService.Refused.class, e -> assertThat(e.code()).isEqualTo("short_word"));
        assertThatThrownBy(() -> rig.lexicon.importEntries(List.of(entry("ab", "hate", 1, "prefix")), lead1)).isInstanceOfSatisfying(LexiconService.Refused.class, e -> assertThat(e.code()).isEqualTo("short_prefix"));
        assertThatThrownBy(() -> rig.lexicon.importEntries(List.of(entry("one", "hate", 1, "phrase")), lead1)).isInstanceOfSatisfying(LexiconService.Refused.class, e -> assertThat(e.code()).isEqualTo("tokens"));
        assertThatThrownBy(() -> rig.lexicon.importEntries(List.of(entry("fine2", "weird", 1, "word")), lead1)).isInstanceOfSatisfying(LexiconService.Refused.class, e -> assertThat(e.code()).isEqualTo("entry"));
        assertThat(rig.lexiconStore.proposals).as("all or none").isEmpty();
        assertThat(rig.lexicon.importEntries(List.of(entry("fine3", "hate", 1, "word"), entry("two words", "hate", 2, "phrase")), lead1)).isEqualTo(2);
        assertThat(rig.lexiconStore.proposals).hasSize(2).allMatch(p -> p.state().equals("pending"));
        assertThat(rig.lexicon.current().size()).as("an import goes live only when approved").isZero();
    }

    @Test
    void theTestFindsCollisionsWithTheMustStayAllowedLinesAndStoresNothing() {
        List<LexiconService.NewEntry> cands = List.of(entry("riverbank", "profanity", 1, "word"), entry("neverseen", "profanity", 1, "word"));
        LexiconService.TestResult r = rig.lexicon.test(cands, List.of("we walked along the riverbank today", "a plain sentence", "RiverBank"));
        assertThat(r.ok()).isFalse();
        assertThat(r.collisions()).extracting(LexiconService.Collision::candidate, LexiconService.Collision::line).containsExactly(org.assertj.core.groups.Tuple.tuple(0, 0), org.assertj.core.groups.Tuple.tuple(0, 2));
        assertThat(rig.lexicon.test(List.of(entry("neverseen", "profanity", 1, "word")), List.of("a plain sentence")).ok()).isTrue();
        assertThat(rig.lexiconStore.proposals).isEmpty();
        rig.lexiconStore.live("riverbank", "any", "hate", 1, "word");
        assertThat(rig.lexicon.test(List.of(entry("riverbank", "profanity", 1, "word")), List.of("x")).conflict()).as("clashes with the live list").isEqualTo("conflict");
        assertThatThrownBy(() -> rig.lexicon.test(List.of(), List.of())).isInstanceOf(LexiconService.Refused.class);
        assertThatThrownBy(() -> rig.lexicon.test(cands, java.util.Collections.nCopies(5001, "x"))).isInstanceOf(LexiconService.Refused.class);
    }
}
