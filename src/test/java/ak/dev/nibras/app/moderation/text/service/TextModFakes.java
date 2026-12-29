package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.moderation.text.rules.TextMod;
import ak.dev.nibras.app.moderation.text.store.AppealStore;
import ak.dev.nibras.app.moderation.text.store.ConfigStore;
import ak.dev.nibras.app.moderation.text.store.DecisionStore;
import ak.dev.nibras.app.moderation.text.store.LexiconStore;
import ak.dev.nibras.app.moderation.text.store.ReviewStore;
import ak.dev.nibras.app.moderation.text.store.StrikeStore;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-memory stand-ins for the stores and the model of text moderation v2, so the service tests need no database, no Spring and no network. They keep
 * the rules the database keeps (one appeal per decision, only an open review can be resolved, only a pending strike can be activated, the same
 * version check for the config).
 */
final class TextModFakes {

    private TextModFakes() {
    }

    /** Placeholder words only: the tests never contain a real insult. */
    static final String WORD_1 = "alphaword", WORD_2 = "betaword";

    // ───────────── the model ─────────────

    static final class FakeModel implements TextModel {
        boolean ready = true;
        Double score = 0.01;                        // every piece gets this score
        List<Double> pieces;                        // or exactly these
        boolean throwOnClassify;
        boolean nullAnswer;
        TextMod.Guard guard;                        // null = the guard answers nothing
        int classifyCalls, guardCalls, lastPieces;
        Duration lastBudget;
        String version = "fake@1";

        @Override
        public boolean ready() {
            return ready;
        }

        @Override
        public List<Double> classify(List<String> p, Duration budget) {
            classifyCalls++;
            lastPieces = p.size();
            lastBudget = budget;
            if (throwOnClassify) throw new IllegalStateException("model exploded");
            if (!ready || nullAnswer) return null;
            if (pieces != null) return pieces;
            List<Double> out = new ArrayList<>();
            for (int i = 0; i < p.size(); i++) out.add(score);
            return out;
        }

        @Override
        public Optional<TextMod.Guard> guard(String text, Duration budget) {
            guardCalls++;
            return Optional.ofNullable(guard);
        }

        @Override
        public String modelVersion() {
            return version;
        }
    }

    // ───────────── decisions ─────────────

    static final class Decisions implements DecisionStore {
        final Map<UUID, Row> rows = new LinkedHashMap<>();
        boolean failInsert;

        @Override
        public void insert(Row r) {
            if (failInsert) throw new IllegalStateException("db down");
            rows.put(r.id(), r);
        }

        final Set<UUID> raised = new java.util.HashSet<>();

        @Override
        public void markRaised(UUID id) {
            raised.add(id);
        }

        @Override
        public boolean raised(UUID id) {
            return raised.contains(id);
        }

        @Override
        public Optional<Row> find(UUID id) {
            return Optional.ofNullable(rows.get(id));
        }

        @Override
        public List<Row> listForUser(UUID userId, Instant since, Instant before, int limit) {
            return rows.values().stream().filter(r -> userId.equals(r.userId()) && r.entityType() != null && !r.createdAt().isBefore(since) && r.createdAt().isBefore(before)
                    && Set.of("limit", "hold", "block", "escalate").contains(r.action())).sorted(Comparator.comparing(Row::createdAt).reversed()).limit(limit).toList();
        }

        @Override
        public Optional<Row> latestForEntity(String t, String ref) {
            return rows.values().stream().filter(r -> t.equals(r.entityType()) && ref.equals(r.entityRef())).max(Comparator.comparing(Row::createdAt));
        }

        @Override
        public void attachCase(UUID id, UUID caseId) {
            rows.computeIfPresent(id, (k, r) -> r.withCaseId(caseId));
        }

        @Override
        public List<Row> rescanCandidates(Instant since, Instant before, int limit) {
            return rows.values().stream().filter(r -> r.rescan() && r.entityType() != null && !r.createdAt().isBefore(since) && r.createdAt().isBefore(before)).limit(limit).toList();
        }

        @Override
        public void clearRescan(UUID id) {
            Row r = rows.get(id);
            if (r != null) rows.put(id, new Row(r.id(), r.createdAt(), r.userId(), r.surface(), r.lang(), r.action(), r.reasons(), r.scoreBucket(), r.guardVerdict(), r.lexiconHits(),
                    r.review(), r.appealable(), r.strike(), r.supportCard(), false, r.modelVersion(), r.configVersion(), r.textHash(), r.entityType(), r.entityRef(), r.revision(),
                    r.caseId(), r.topCategory()));
        }

        @Override
        public int deleteForUser(UUID userId) {
            int[] n = {0};
            rows.values().removeIf(r -> userId.equals(r.userId()) && ++n[0] > 0);
            return n[0];
        }

        @Override
        public int deleteOlderThan(Instant before) {
            int[] n = {0};
            rows.values().removeIf(r -> r.createdAt().isBefore(before) && ++n[0] > 0);
            return n[0];
        }

        @Override
        public List<StatRow> stats(int weeks) {
            return List.of();
        }

        Row only() {
            assert rows.size() == 1 : rows.size() + " rows";
            return rows.values().iterator().next();
        }
    }

    // ───────────── reviews ─────────────

    static final class Reviews implements ReviewStore {
        final Map<Long, Item> items = new LinkedHashMap<>();
        final AtomicLong seq = new AtomicLong();
        final Decisions decisions;

        Reviews(Decisions d) {
            this.decisions = d;
        }

        @Override
        public long insert(UUID decisionId, int priority, String text, Instant now, Instant expiresAt) {
            DecisionStore.Row d = decisions.rows.get(decisionId);
            long id = seq.incrementAndGet();
            items.put(id, new Item(id, decisionId, priority, text, now, expiresAt, false, "open", null, null, d.lang(), d.surface(), d.action(), d.scoreBucket(), d.topCategory(),
                    d.guardVerdict(), d.userId(), d.caseId(), d.entityType(), d.strike()));
            return id;
        }

        private Item fresh(Item i) {
            DecisionStore.Row d = decisions.rows.get(i.decisionId());
            return d == null ? i : new Item(i.id(), i.decisionId(), i.priority(), i.text(), i.createdAt(), i.expiresAt(), i.legalHold(), i.status(), i.reviewer(), i.resolvedAt(),
                    d.lang(), d.surface(), d.action(), d.scoreBucket(), d.topCategory(), d.guardVerdict(), d.userId(), d.caseId(), d.entityType(), d.strike());
        }

        @Override
        public Optional<Item> find(long id, boolean includeText) {
            Item i = items.get(id);
            if (i == null) return Optional.empty();
            Item f = fresh(i);
            return Optional.of(includeText ? f : new Item(f.id(), f.decisionId(), f.priority(), null, f.createdAt(), f.expiresAt(), f.legalHold(), f.status(), f.reviewer(),
                    f.resolvedAt(), f.lang(), f.surface(), f.action(), f.scoreBucket(), f.topCategory(), f.guardVerdict(), f.userId(), f.caseId(), f.entityType(), f.strike()));
        }

        @Override
        public Optional<Item> findByDecision(UUID decisionId) {
            return items.values().stream().filter(i -> i.decisionId().equals(decisionId)).findFirst().map(this::fresh);
        }

        Instant now = Instant.now();

        @Override
        public Optional<Item> openForEntity(String entityType, String entityRef) {
            return items.values().stream().map(this::fresh).filter(i -> i.status().equals("open") && entityType.equals(i.entityType())
                    && entityRef.equals(decisions.rows.get(i.decisionId()).entityRef())).min(Comparator.comparingInt(Item::priority).thenComparingLong(Item::id));
        }

        @Override
        public List<Item> openQueue(Set<String> langs, Set<Integer> priorities, Cursor after, int limit) {
            return items.values().stream().map(this::fresh).filter(i -> (i.status().equals("open") && (i.expiresAt().isAfter(now) || i.priority() <= 2) || i.status().equals("escalated")) && (langs == null || langs.contains(i.lang()))
                            && (priorities == null || priorities.contains(i.priority())) && (after == null || i.priority() > after.priority() || (i.priority() == after.priority() && i.id() > after.id())))
                    .sorted(Comparator.comparingInt(Item::priority).thenComparingLong(Item::id)).limit(limit).toList();
        }

        @Override
        public boolean resolve(long id, String status, UUID reviewer, Instant now) {
            Item i = items.get(id);
            if (i == null || !(i.status().equals("open") || (i.status().equals("escalated") && !status.equals("escalated")))) return false;
            items.put(id, new Item(i.id(), i.decisionId(), status.equals("escalated") ? 1 : i.priority(), i.text(), i.createdAt(), i.expiresAt(), i.legalHold(), status, reviewer, now, i.lang(), i.surface(), i.action(),
                    i.scoreBucket(), i.topCategory(), i.guardVerdict(), i.userId(), i.caseId(), i.entityType(), i.strike()));
            return true;
        }

        @Override
        public void setLegalHold(long id, boolean hold) {
            Item i = items.get(id);
            if (i != null) items.put(id, new Item(i.id(), i.decisionId(), i.priority(), i.text(), i.createdAt(), i.expiresAt(), hold, i.status(), i.reviewer(), i.resolvedAt(), i.lang(),
                    i.surface(), i.action(), i.scoreBucket(), i.topCategory(), i.guardVerdict(), i.userId(), i.caseId(), i.entityType(), i.strike()));
        }

        @Override
        public int purgeExpired(Instant now) {
            int before = items.size();
            // the same rules as the database: answered and low-priority open copies go; an unanswered hold or child-safety item and an escalated one keep the row
            items.values().removeIf(i -> i.expiresAt().isBefore(now) && !i.legalHold()
                    && (i.status().equals("upheld") || i.status().equals("overturned") || (i.status().equals("open") && i.priority() == 3)));
            int scrubbed = 0;
            for (Map.Entry<Long, Item> e : new ArrayList<>(items.entrySet())) {
                Item i = e.getValue();
                if (i.expiresAt().isBefore(now) && !i.legalHold() && !"-".equals(i.text()) && ((i.status().equals("open") && i.priority() <= 2) || i.status().equals("escalated"))) {
                    items.put(e.getKey(), new Item(i.id(), i.decisionId(), i.priority(), "-", i.createdAt(), i.expiresAt(), i.legalHold(), i.status(), i.reviewer(), i.resolvedAt(), i.lang(),
                            i.surface(), i.action(), i.scoreBucket(), i.topCategory(), i.guardVerdict(), i.userId(), i.caseId(), i.entityType(), i.strike()));
                    scrubbed++;
                }
            }
            return before - items.size() + scrubbed;
        }

        @Override
        public int deleteForUser(UUID userId) {
            int before = items.size();
            items.values().removeIf(i -> userId.equals(fresh(i).userId()) && !i.legalHold());
            return before - items.size();
        }

        @Override
        public List<QueueAge> queueAges(Instant now) {
            return List.of();
        }
    }

    // ───────────── appeals ─────────────

    static final class Appeals implements AppealStore {
        final Map<Long, Row> rows = new LinkedHashMap<>();
        final AtomicLong seq = new AtomicLong();
        final Decisions decisions;
        final Reviews reviews;

        Appeals(Decisions d, Reviews r) {
            this.decisions = d;
            this.reviews = r;
        }

        @Override
        public Optional<Long> insert(UUID decisionId, UUID userId, String note, Instant now) {
            if (rows.values().stream().anyMatch(r -> r.decisionId().equals(decisionId))) return Optional.empty();
            long id = seq.incrementAndGet();
            rows.put(id, new Row(id, decisionId, userId, note, now, "open", null, null));
            return Optional.of(id);
        }

        @Override
        public Optional<Row> find(long id) {
            return Optional.ofNullable(rows.get(id));
        }

        @Override
        public Optional<Row> findByDecision(UUID decisionId) {
            return rows.values().stream().filter(r -> r.decisionId().equals(decisionId)).findFirst();
        }

        @Override
        public List<Item> listOpen(long afterId, int limit) {
            List<Item> out = new ArrayList<>();
            for (Row r : rows.values()) {
                if (!r.status().equals("open") || r.id() <= afterId) continue;
                DecisionStore.Row d = decisions.rows.get(r.decisionId());
                UUID first = reviews.findByDecision(r.decisionId()).map(ReviewStore.Item::reviewer).orElse(null);
                out.add(new Item(r, d.surface(), d.lang(), d.action(), first, d.caseId(), d.entityType()));
                if (out.size() == limit) break;
            }
            return out;
        }

        @Override
        public boolean resolve(long id, String status, UUID reviewer, Instant now) {
            Row r = rows.get(id);
            if (r == null || !r.status().equals("open")) return false;
            rows.put(id, new Row(r.id(), r.decisionId(), r.userId(), r.note(), r.createdAt(), status, reviewer, now));
            return true;
        }

        @Override
        public int deleteForUser(UUID userId) {
            int before = rows.size();
            rows.values().removeIf(r -> r.userId().equals(userId));
            return before - rows.size();
        }

        @Override
        public List<LangStat> overturnByLang(Instant since) {
            return List.of();
        }

        @Override
        public long[] openCountAndOldestMinutes(Instant now) {
            return new long[]{rows.values().stream().filter(r -> r.status().equals("open")).count(), 0};
        }
    }

    // ───────────── strikes ─────────────

    static final class Strikes implements StrikeStore {
        final Map<UUID, Row> byDecision = new LinkedHashMap<>();
        final AtomicLong seq = new AtomicLong();
        Decisions decisions;

        @Override
        public Optional<Row> liveForEntity(String entityType, String entityRef) {
            if (decisions == null) return Optional.empty();
            return byDecision.values().stream().filter(r -> {
                DecisionStore.Row d = decisions.rows.get(r.decisionId());
                return d != null && entityType.equals(d.entityType()) && entityRef.equals(d.entityRef()) && (r.state().equals("pending") || (r.state().equals("active")));
            }).findFirst();
        }

        @Override
        public void insertPending(UUID userId, UUID decisionId, Instant now) {
            byDecision.putIfAbsent(decisionId, new Row(seq.incrementAndGet(), userId, decisionId, "pending", now, null, null));
        }

        @Override
        public void insertActive(UUID userId, UUID decisionId, Instant now, Instant expiresAt) {
            byDecision.putIfAbsent(decisionId, new Row(seq.incrementAndGet(), userId, decisionId, "active", now, now, expiresAt));
        }

        @Override
        public boolean activate(UUID decisionId, Instant now, Instant expiresAt) {
            Row r = byDecision.get(decisionId);
            if (r == null || !r.state().equals("pending")) return false;
            byDecision.put(decisionId, new Row(r.id(), r.userId(), decisionId, "active", r.createdAt(), now, expiresAt));
            return true;
        }

        @Override
        public boolean cancel(UUID decisionId) {
            Row r = byDecision.get(decisionId);
            if (r == null || r.state().equals("cancelled")) return false;
            byDecision.put(decisionId, new Row(r.id(), r.userId(), decisionId, "cancelled", r.createdAt(), null, null));
            return true;
        }

        @Override
        public Optional<Row> findByDecision(UUID decisionId) {
            return Optional.ofNullable(byDecision.get(decisionId));
        }

        @Override
        public long activeCount(UUID userId, Instant now) {
            return byDecision.values().stream().filter(r -> r.userId().equals(userId) && r.state().equals("active") && r.expiresAt().isAfter(now)).count();
        }

        @Override
        public int deleteForUser(UUID userId) {
            int before = byDecision.size();
            byDecision.values().removeIf(r -> r.userId().equals(userId));
            return before - byDecision.size();
        }
    }

    // ───────────── config ─────────────

    static class Config implements ConfigStore {
        Snapshot snap;
        final List<AuditRow> audit = new ArrayList<>();
        int loads;

        Config() {
            Map<String, Surface> m = new LinkedHashMap<>();
            for (String s : TextMod.SURFACES) m.put(s, new Surface("off", 0));
            snap = new Snapshot(1, null, true, true, 0.5, 90, m, null, null);
        }

        Config set(String surface, String mode, int percent) {
            Map<String, Surface> m = new LinkedHashMap<>(snap.surfaces());
            m.put(surface, new Surface(mode, percent));
            snap = new Snapshot(snap.version(), snap.thresholdsJson(), snap.guardEnabled(), snap.guardAllUncovered(), snap.guardFrom(), snap.strikeDays(), m, null, null);
            return this;
        }

        Config all(String mode, int percent) {
            for (String s : TextMod.SURFACES) set(s, mode, percent);
            return this;
        }

        @Override
        public Snapshot load() {
            loads++;
            return snap;
        }

        @Override
        public long save(long expectedVersion, Snapshot next, UUID by, String beforeJson, String afterJson, Instant now) {
            if (snap.version() != expectedVersion) return -1;
            snap = new Snapshot(expectedVersion + 1, next.thresholdsJson(), next.guardEnabled(), next.guardAllUncovered(), next.guardFrom(), next.strikeDays(), next.surfaces(), now, by);
            audit.add(new AuditRow(now, by, afterJson));
            return snap.version();
        }

        @Override
        public List<AuditRow> history(int limit) {
            return audit;
        }
    }

    // ───────────── the word list ─────────────

    static final class Lexicon implements LexiconStore {
        final List<Entry> entries = new ArrayList<>();
        final List<Proposal> proposals = new ArrayList<>();
        final AtomicLong seq = new AtomicLong();

        @Override
        public List<TextMod.LexEntry> activeEntries() {
            return entries.stream().filter(Entry::active).map(e -> new TextMod.LexEntry(e.term(), e.lang(), e.category(), e.severity(), e.match())).toList();
        }

        @Override
        public List<Entry> entries(boolean active, String lang, long afterId, int limit) {
            return entries.stream().filter(e -> e.active() == active && e.id() > afterId && (lang == null || lang.equals(e.lang()))).limit(limit).toList();
        }

        @Override
        public List<Proposal> proposals(String state, String lang, long afterId, int limit) {
            return proposals.stream().filter(p -> p.state().equals(state) && p.id() > afterId && (lang == null || lang.equals(p.lang()))).limit(limit).toList();
        }

        @Override
        public long addProposal(String term, String lang, String category, int severity, String match, Long replacesId, UUID addedBy, Instant now) {
            long id = seq.incrementAndGet();
            proposals.add(new Proposal(id, term, lang, category, severity, match, replacesId, "pending", addedBy, now, null));
            return id;
        }

        @Override
        public Optional<Proposal> findProposal(long id) {
            return proposals.stream().filter(p -> p.id() == id).findFirst();
        }

        @Override
        public Optional<Entry> findEntry(long id) {
            return entries.stream().filter(e -> e.id() == id).findFirst();
        }

        @Override
        public boolean approve(long proposalId, UUID approver, String skeleton, Instant now) {
            Proposal p = findProposal(proposalId).orElse(null);
            if (p == null || !p.state().equals("pending")) return false;
            if (p.addedBy().equals(approver)) throw new IllegalStateException("same_person");
            proposals.set(proposals.indexOf(p), new Proposal(p.id(), p.term(), p.lang(), p.category(), p.severity(), p.match(), p.replacesId(), "approved", p.addedBy(), p.createdAt(), approver));
            entries.add(new Entry(seq.incrementAndGet(), p.term(), p.lang(), p.category(), p.severity(), p.match(), true, p.addedBy(), approver, now));
            if (p.replacesId() != null) disable(p.replacesId(), approver, now);
            return true;
        }

        @Override
        public boolean reject(long proposalId, UUID by, Instant now) {
            Proposal p = findProposal(proposalId).orElse(null);
            if (p == null || !p.state().equals("pending") || p.addedBy().equals(by)) return false;
            proposals.set(proposals.indexOf(p), new Proposal(p.id(), p.term(), p.lang(), p.category(), p.severity(), p.match(), p.replacesId(), "rejected", p.addedBy(), p.createdAt(), by));
            return true;
        }

        @Override
        public boolean withdraw(long proposalId, UUID by) {
            Proposal p = findProposal(proposalId).orElse(null);
            if (p == null || !p.state().equals("pending") || !p.addedBy().equals(by)) return false;
            proposals.remove(p);
            return true;
        }

        @Override
        public boolean disable(long entryId, UUID by, Instant now) {
            for (int i = 0; i < entries.size(); i++) {
                Entry e = entries.get(i);
                if (e.id() == entryId && e.active()) {
                    entries.set(i, new Entry(e.id(), e.term(), e.lang(), e.category(), e.severity(), e.match(), false, e.addedBy(), e.approvedBy(), e.addedAt()));
                    return true;
                }
            }
            return false;
        }

        /** A live entry, added by one person and approved by another (the test fixture, no proposal needed). */
        void live(String term, String lang, String category, int severity, String match) {
            entries.add(new Entry(seq.incrementAndGet(), term, lang, category, severity, match, true, UUID.randomUUID(), UUID.randomUUID(), Instant.now()));
        }
    }
}
