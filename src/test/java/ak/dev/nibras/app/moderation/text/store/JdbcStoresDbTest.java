package ak.dev.nibras.app.moderation.text.store;

import ak.dev.nibras.app.moderation.text.store.jdbc.JdbcAppealStore;
import ak.dev.nibras.app.moderation.text.store.jdbc.JdbcConfigStore;
import ak.dev.nibras.app.moderation.text.store.jdbc.JdbcDecisionStore;
import ak.dev.nibras.app.moderation.text.store.jdbc.JdbcLexiconStore;
import ak.dev.nibras.app.moderation.text.store.jdbc.JdbcReviewStore;
import ak.dev.nibras.app.moderation.text.store.jdbc.JdbcStrikeStore;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The JDBC stores against a REAL Postgres, opt-in and only on a throwaway database. Skipped unless {@code -Dmodtext.testdb=<name>} is given, and the
 * name must contain test, tmp, scratch or throwaway: never the owner's {@code irc}. How to run (migrations 044 and 045 must be applied to it):
 * <pre>
 *   createdb -h localhost nibras_modtext_throwaway_test
 *   (apply the SQL of 044 and 045, see docs/moderation/PHASE2_BACKEND.md)
 *   mvn -o test -Dtest=JdbcStoresDbTest -Dmodtext.testdb=nibras_modtext_throwaway_test
 *   dropdb -h localhost nibras_modtext_throwaway_test
 * </pre>
 * Every test cleans the seven tables it touches (but keeps the config seed).
 */
class JdbcStoresDbTest {

    private JdbcTemplate jdbc;
    private final Instant now = Instant.parse("2026-12-29T10:00:00Z");

    @BeforeEach
    void connect() {
        String name = System.getProperty("modtext.testdb");
        Assumptions.assumeTrue(name != null && name.matches("(?i).*(test|tmp|scratch|throwaway).*") && !name.equalsIgnoreCase("irc"), "set -Dmodtext.testdb=<throwaway db name>");
        DriverManagerDataSource ds = new DriverManagerDataSource("jdbc:postgresql://localhost/" + name, System.getProperty("modtext.testdb.user", System.getProperty("user.name")),
                System.getProperty("modtext.testdb.password", ""));
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("DELETE FROM mod_text_decision");                       // cascades to review, appeal, strike
        jdbc.execute("DELETE FROM mod_lexicon_proposal");
        jdbc.execute("DELETE FROM mod_lexicon");
    }

    private DecisionStore.Row row(UUID user, String action, String entityRef) {
        return new DecisionStore.Row(UUID.randomUUID(), now, user, "comment", "en", action, List.of("score"), 9, null, 0, true, true, "after_review", false, false, "m@1", "c1",
                new byte[16], "POST_COMMENT", entityRef, 1, null, "harassment");
    }

    @Test
    void decisionsReviewsAppealsAndStrikesRoundTripAndCascade() {
        JdbcDecisionStore decisions = new JdbcDecisionStore(jdbc);
        JdbcReviewStore reviews = new JdbcReviewStore(jdbc);
        JdbcAppealStore appeals = new JdbcAppealStore(jdbc);
        JdbcStrikeStore strikes = new JdbcStrikeStore(jdbc);
        UUID alice = UUID.randomUUID(), rev = UUID.randomUUID();
        DecisionStore.Row d = row(alice, "block", "ref1");
        decisions.insert(d);
        assertThat(decisions.find(d.id())).isPresent().get().satisfies(x -> {
            assertThat(x.action()).isEqualTo("block");
            assertThat(x.topCategory()).isEqualTo("harassment");
            assertThat(x.textHash()).hasSize(16);
        });
        assertThat(decisions.listForUser(alice, now.minus(Duration.ofDays(30)), now.plusSeconds(1), 10)).hasSize(1);
        assertThat(decisions.latestForEntity("POST_COMMENT", "ref1")).isPresent();
        decisions.attachCase(d.id(), UUID.randomUUID());
        assertThat(decisions.find(d.id()).orElseThrow().caseId()).isNotNull();

        long review = reviews.insert(d.id(), 2, "the text of the copy", now, now.plus(Duration.ofDays(30)));
        assertThat(reviews.find(review, false).orElseThrow().text()).isNull();
        assertThat(reviews.find(review, true).orElseThrow().text()).isEqualTo("the text of the copy");
        assertThat(reviews.openQueue(Set.of("en"), Set.of(2), null, 10)).hasSize(1);
        assertThat(reviews.openQueue(Set.of("ar"), null, null, 10)).isEmpty();
        assertThat(reviews.resolve(review, "upheld", rev, now)).isTrue();
        assertThat(reviews.resolve(review, "overturned", rev, now)).as("only once").isFalse();

        strikes.insertPending(alice, d.id(), now);
        assertThat(strikes.activeCount(alice, now)).isZero();
        assertThat(strikes.activate(d.id(), now, now.plus(Duration.ofDays(90)))).isTrue();
        assertThat(strikes.activeCount(alice, now)).isEqualTo(1);
        assertThat(strikes.activeCount(alice, now.plus(Duration.ofDays(91)))).isZero();
        assertThat(strikes.cancel(d.id())).isTrue();
        assertThat(strikes.activeCount(alice, now)).isZero();

        Optional<Long> appeal = appeals.insert(d.id(), alice, "please", now);
        assertThat(appeal).isPresent();
        assertThat(appeals.insert(d.id(), alice, "again", now)).as("one appeal per decision").isEmpty();
        assertThat(appeals.listOpen(0, 10)).hasSize(1);
        assertThat(appeals.openCountAndOldestMinutes(now.plusSeconds(600))[0]).isEqualTo(1);
        assertThat(appeals.resolve(appeal.get(), "overturned", UUID.randomUUID(), now)).isTrue();
        assertThat(appeals.overturnByLang(now.minus(Duration.ofDays(1)))).anySatisfy(s -> assertThat(s.overturned()).isEqualTo(1));

        assertThat(reviews.purgeExpired(now.plus(Duration.ofDays(31)))).isEqualTo(1);
        decisions.clearRescan(d.id());
        assertThat(decisions.stats(4)).isNotEmpty();
        assertThat(decisions.deleteForUser(alice)).isEqualTo(1);
        assertThat(strikes.findByDecision(d.id())).as("the delete cascades").isEmpty();
        assertThat(appeals.findByDecision(d.id())).isEmpty();
    }

    @Test
    void aLegalHoldKeepsACopyPastItsExpiry() {
        JdbcDecisionStore decisions = new JdbcDecisionStore(jdbc);
        JdbcReviewStore reviews = new JdbcReviewStore(jdbc);
        DecisionStore.Row d = row(UUID.randomUUID(), "block", "ref2");
        decisions.insert(d);
        long id = reviews.insert(d.id(), 1, "copy", now, now.plus(Duration.ofDays(30)));
        reviews.setLegalHold(id, true);
        assertThat(reviews.purgeExpired(now.plus(Duration.ofDays(40)))).isZero();
        assertThat(reviews.find(id, false)).isPresent();
    }

    @Test
    void theConfigIsSavedOnlyWithTheRightVersionAndAudited() {
        JdbcConfigStore store = new JdbcConfigStore(jdbc);
        ConfigStore.Snapshot s = store.load();
        long version = s.version();
        Map<String, ConfigStore.Surface> surfaces = new java.util.LinkedHashMap<>(s.surfaces());
        surfaces.put("comment", new ConfigStore.Surface("shadow", 0));
        ConfigStore.Snapshot next = new ConfigStore.Snapshot(version, s.thresholdsJson(), s.guardEnabled(), s.guardAllUncovered(), s.guardFrom(), s.strikeDays(), surfaces, null, null);
        UUID lead = UUID.randomUUID();
        assertThat(store.save(version + 5, next, lead, "{}", "{\"version\":1}", now)).as("a stale version saves nothing").isEqualTo(-1);
        long saved = store.save(version, next, lead, "{}", "{\"version\":" + (version + 1) + "}", now);
        assertThat(saved).isEqualTo(version + 1);
        assertThat(store.load().surfaces().get("comment").mode()).isEqualTo("shadow");
        assertThat(store.history(5)).isNotEmpty();
        store.save(saved, s, lead, "{}", "{}", now);                               // put it back for the next run
    }

    @Test
    void theLexiconProposalNeedsASecondPersonAndAReplacementDisablesTheOldEntry() {
        JdbcLexiconStore lex = new JdbcLexiconStore(jdbc);
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        long p = lex.addProposal("alphaword", "any", "harassment", 2, "word", null, a, now);
        assertThat(lex.proposals("pending", null, 0, 10)).hasSize(1);
        assertThat(lex.activeEntries()).isEmpty();
        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, () -> lex.approve(p, a, "alphaword", now));
        assertThat(lex.approve(p, b, "alphaword", now)).isTrue();
        assertThat(lex.activeEntries()).hasSize(1);
        long entry = lex.entries(true, null, 0, 10).get(0).id();
        long p2 = lex.addProposal("alphaword", "any", "harassment", 3, "word", entry, a, now);                  // the same word edited: the row is updated in place
        assertThat(lex.approve(p2, b, "alphaword", now)).isTrue();
        assertThat(lex.activeEntries()).hasSize(1).allMatch(e -> e.severity() == 3);
        long p4 = lex.addProposal("gammaword", "any", "harassment", 1, "word", entry, a, now);                  // another word replacing it: the old one is switched off
        assertThat(lex.approve(p4, b, "gammaword", now)).isTrue();
        assertThat(lex.findEntry(entry).orElseThrow().active()).isFalse();
        assertThat(lex.activeEntries()).hasSize(1).allMatch(e -> e.term().equals("gammaword"));
        long p3 = lex.addProposal("betaword", "any", "hate", 1, "word", null, a, now);
        assertThat(lex.withdraw(p3, b)).as("only the author withdraws").isFalse();
        assertThat(lex.withdraw(p3, a)).isTrue();
    }

    // ───────────── review fixes (047): one item one strike, one open review, escalated stays, expiry scrubs, raised ─────────────

    @Test
    void theReviewFixesWorkOnARealDatabase() {
        JdbcDecisionStore decisions = new JdbcDecisionStore(jdbc);
        JdbcReviewStore reviews = new JdbcReviewStore(jdbc);
        JdbcStrikeStore strikes = new JdbcStrikeStore(jdbc);
        UUID alice = UUID.randomUUID(), rev1 = UUID.randomUUID(), rev2 = UUID.randomUUID();
        DecisionStore.Row d1 = row(alice, "hold", "item-A");
        decisions.insert(d1);
        long r1 = reviews.insert(d1.id(), 2, "copy one", now, now.plus(Duration.ofDays(30)));
        strikes.insertPending(alice, d1.id(), now);

        // one item, one live strike and one open review (looked up by the item)
        assertThat(strikes.liveForEntity("POST_COMMENT", "item-A")).isPresent().get().satisfies(x -> assertThat(x.decisionId()).isEqualTo(d1.id()));
        assertThat(strikes.liveForEntity("POST_COMMENT", "item-B")).isEmpty();
        assertThat(reviews.openForEntity("POST_COMMENT", "item-A")).isPresent().get().satisfies(x -> assertThat(x.id()).isEqualTo(r1));
        assertThat(reviews.openForEntity("POST_COMMENT", "item-B")).isEmpty();

        // raised: false until marked
        assertThat(decisions.raised(d1.id())).isFalse();
        decisions.markRaised(d1.id());
        assertThat(decisions.raised(d1.id())).isTrue();

        // escalated: leaves the open state, goes to priority 1, stays listed, takes ONE final answer
        assertThat(reviews.resolve(r1, "escalated", rev1, now.plusSeconds(5))).isTrue();
        assertThat(reviews.find(r1, false).get().priority()).isEqualTo(1);
        assertThat(reviews.openQueue(null, Set.of(1), null, 10)).extracting(ReviewStore.Item::id).contains(r1);
        assertThat(reviews.openQueue(null, Set.of(2, 3), null, 10)).isEmpty();
        assertThat(reviews.resolve(r1, "escalated", rev2, now.plusSeconds(6))).as("not escalated twice").isFalse();
        assertThat(reviews.queueAges(now.plusSeconds(10))).extracting(ReviewStore.QueueAge::priority).contains(1);
        assertThat(reviews.resolve(r1, "upheld", rev2, now.plusSeconds(7))).isTrue();
        assertThat(reviews.openQueue(null, null, null, 10)).isEmpty();
        assertThat(reviews.resolve(r1, "overturned", rev2, now.plusSeconds(8))).as("answered once").isFalse();

        // expiry: an unanswered hold keeps its row and loses its text; an answered copy is deleted; an escalated one stays
        DecisionStore.Row d2 = row(alice, "hold", "item-C"), d3 = row(alice, "hold", "item-D"), d4 = row(alice, "block", "item-E");
        decisions.insert(d2);
        decisions.insert(d3);
        decisions.insert(d4);
        long r2 = reviews.insert(d2.id(), 2, "copy two", now, now.plus(Duration.ofDays(30)));
        long r3 = reviews.insert(d3.id(), 2, "copy three", now, now.plus(Duration.ofDays(30)));
        long r4 = reviews.insert(d4.id(), 3, "copy four", now, now.plus(Duration.ofDays(30)));
        reviews.resolve(r3, "escalated", rev1, now.plusSeconds(1));
        Instant later = now.plus(Duration.ofDays(31));
        assertThat(reviews.purgeExpired(later)).isGreaterThanOrEqualTo(3);                      // r1 deleted (answered), r4 deleted (priority 3), r2 and r3 scrubbed
        assertThat(reviews.find(r1, false)).isEmpty();
        assertThat(reviews.find(r4, false)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT text_snapshot FROM mod_text_review WHERE id = ?", String.class, r2)).isEqualTo("-");
        assertThat(jdbc.queryForObject("SELECT text_snapshot FROM mod_text_review WHERE id = ?", String.class, r3)).isEqualTo("-");
        assertThat(reviews.purgeExpired(later)).as("idempotent").isZero();
        assertThat(reviews.find(r2, true).get().text()).as("only the dash is left").isEqualTo("-");
    }
}
