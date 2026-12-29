package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.moderation.text.rules.TextMod;
import ak.dev.nibras.app.moderation.text.store.LexiconStore;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The word list (BRIEF 5.4). Entries are added by one lead and approved by ANOTHER (a proposal first, then the list); the matcher reads the list
 * through a Redis copy that lives 60 seconds (key {@code modtext:lexicon:v1}); if Redis is down the list is read from the database. A new copy is
 * checked with {@link TextMod#prepareLexicon} BEFORE it replaces the old one: if it is refused (a conflict, a bad entry, too many entries) the
 * old list stays and an admin sees the reason on the status screen. The words are never logged and the repository ships no word (decision X12).
 */
@Slf4j
@Service
public class LexiconService {

    public static final String REDIS_KEY = "modtext:lexicon:v1";
    public static final Duration REDIS_TTL = Duration.ofSeconds(60);
    static final long LOCAL_MS = 15_000;

    /** Why the last refresh was refused (a fixed code of {@code prepareLexicon}), and when. */
    public record Refusal(String code, Instant at) {
    }

    /** A refused change; the code is a fixed word. */
    public static class Refused extends RuntimeException {
        private final String code;

        public Refused(String code) {
            super(code);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    /** One entry as typed by a lead (or one CSV row parsed in the browser). */
    public record NewEntry(String term, String lang, String category, int severity, String match) {
    }

    public record Collision(int candidate, int line) {
    }

    public record TestResult(boolean ok, List<Collision> collisions, String conflict) {
    }

    private final LexiconStore store;
    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final TextModMetrics metrics;
    private final Clock clock;

    private volatile TextMod.PreparedLexicon prepared;
    private volatile long loadedAt;
    private volatile Refusal refusal;

    @Autowired
    public LexiconService(LexiconStore store, StringRedisTemplate redis, ObjectMapper mapper, TextModMetrics metrics) {
        this(store, redis, mapper, metrics, Clock.systemUTC());
    }

    public LexiconService(LexiconStore store, StringRedisTemplate redis, ObjectMapper mapper, TextModMetrics metrics, Clock clock) {
        this.store = store;
        this.redis = redis;
        this.mapper = mapper;
        this.metrics = metrics;
        this.clock = clock;
    }

    // ───────────── reading ─────────────

    /** The list the matcher uses now (never null; empty when nothing was ever loaded). */
    public TextMod.PreparedLexicon current() {
        long now = clock.millis();
        TextMod.PreparedLexicon p = prepared;
        if (p != null && now - loadedAt < LOCAL_MS) return p;
        synchronized (this) {
            p = prepared;
            if (p != null && now - loadedAt < LOCAL_MS) return p;
            try {
                List<TextMod.LexEntry> entries = fromRedis();
                boolean fromCache = entries != null;
                if (entries == null) entries = store.activeEntries();
                TextMod.Result<TextMod.PreparedLexicon> r = prepareClean(entries);
                if (!r.ok() && fromCache) {                                   // a bad cached copy: ask the database once before refusing
                    dropCache();
                    entries = store.activeEntries();
                    r = prepareClean(entries);
                    fromCache = false;
                }
                if (r.ok()) {
                    prepared = r.value();
                    refusal = null;
                    if (!fromCache) toRedis(entries);
                } else {
                    refusal = new Refusal(r.code(), clock.instant());
                    metrics.count("lexicon.refused");
                    log.warn("[MODTEXT] new word list refused ({}); the old list stays", r.code());
                    if (prepared == null) prepared = prepareClean(List.of()).value();
                }
            } catch (Exception e) {
                metrics.count("lexicon.load_failed");
                log.warn("[MODTEXT] word list could not be loaded ({}); the old list stays", e.getClass().getSimpleName());
                if (prepared == null) prepared = prepareClean(List.of()).value();
            }
            loadedAt = now;
            return prepared;
        }
    }

    public Optional<Refusal> lastRefusal() {
        return Optional.ofNullable(refusal);
    }

    private List<TextMod.LexEntry> fromRedis() {
        try {
            String json = redis.opsForValue().get(REDIS_KEY);
            if (json == null) return null;
            List<String[]> rows = mapper.readValue(json, new TypeReference<>() {
            });
            List<TextMod.LexEntry> out = new ArrayList<>(rows.size());
            for (String[] r : rows) out.add(new TextMod.LexEntry(r[0], r[1], r[2], Integer.parseInt(r[3]), r[4]));
            return out;
        } catch (Exception e) {
            log.debug("[MODTEXT] word list cache not readable ({}); using the database", e.getClass().getSimpleName());
            return null;
        }
    }

    private void toRedis(List<TextMod.LexEntry> entries) {
        try {
            List<String[]> rows = new ArrayList<>(entries.size());
            for (TextMod.LexEntry e : entries) rows.add(new String[]{e.term(), e.lang(), e.category(), String.valueOf(e.severity()), e.match()});
            redis.opsForValue().set(REDIS_KEY, mapper.writeValueAsString(rows), REDIS_TTL);
        } catch (Exception e) {
            log.debug("[MODTEXT] word list cache not written ({})", e.getClass().getSimpleName());
        }
    }

    private void dropCache() {
        try {
            redis.delete(REDIS_KEY);
        } catch (Exception e) {
            log.debug("[MODTEXT] word list cache not cleared ({})", e.getClass().getSimpleName());
        }
    }

    /** After a change: the next call reads the database again. */
    public void invalidate() {
        dropCache();
        loadedAt = 0;
    }

    // ───────────── checking an entry ─────────────

    /** {@link TextMod#prepareLexicon} on terms with the hidden characters removed, so a term and a text fold the same way (see {@link TextPrep}). */
    static TextMod.Result<TextMod.PreparedLexicon> prepareClean(List<TextMod.LexEntry> entries) {
        List<TextMod.LexEntry> clean = new ArrayList<>();
        if (entries != null) {
            for (TextMod.LexEntry e : entries) {
                clean.add(e == null || e.term() == null ? e : new TextMod.LexEntry(TextPrep.preClean(e.term()), e.lang(), e.category(), e.severity(), e.match()));
            }
        }
        return TextMod.prepareLexicon(clean);
    }

    /** The refusal code of one entry typed by a person, or null when it is fine on its own. */
    public static String validateEntry(NewEntry e) {
        if (e == null || e.term() == null || e.term().isBlank() || e.term().length() > 80) return "term";
        TextMod.Skeleton sk = TextPrep.skeleton(e.term());
        if (sk.text().isBlank()) return "term";
        if (sk.text().codePointCount(0, sk.text().length()) > 80) return "skeleton_long";
        TextMod.Result<TextMod.PreparedLexicon> r = prepareClean(List.of(new TextMod.LexEntry(e.term(), e.lang(), e.category(), e.severity(), e.match())));
        return r.ok() ? null : r.code();
    }

    // ───────────── changing it (two people) ─────────────

    /** A lead proposes a new entry, or an edit of a live one ({@code replacesId}). Nothing is live until another lead approves. */
    @Transactional
    public long propose(NewEntry e, Long replacesId, UUID by) {
        String bad = validateEntry(e);
        if (bad != null) throw new Refused(bad);
        if (replacesId != null && store.findEntry(replacesId).isEmpty()) throw new Refused("replaces");
        return store.addProposal(e.term().trim(), e.lang(), e.category(), e.severity(), e.match(), replacesId, by, clock.instant());
    }

    /** A CSV import: every row becomes a proposal (nothing is live), at most {@link TextMod#MAX_LEXICON} rows, all or none. */
    @Transactional
    public int importEntries(List<NewEntry> rows, UUID by) {
        if (rows == null || rows.isEmpty()) throw new Refused("empty");
        if (rows.size() > TextMod.MAX_LEXICON) throw new Refused("size");
        for (NewEntry e : rows) {
            String bad = validateEntry(e);
            if (bad != null) throw new Refused(bad);
        }
        TextMod.Result<TextMod.PreparedLexicon> whole = prepareClean(withAll(store.activeEntries(), rows));
        if (!whole.ok()) throw new Refused(whole.code());
        Instant now = clock.instant();
        for (NewEntry e : rows) store.addProposal(e.term().trim(), e.lang(), e.category(), e.severity(), e.match(), null, by, now);
        return rows.size();
    }

    /** The second person approves: the whole new list is checked first; if it is refused nothing changes and the code says why. */
    @Transactional
    public void approve(long proposalId, UUID approver) {
        LexiconStore.Proposal p = store.findProposal(proposalId).orElseThrow(() -> new Refused("not_found"));
        if (!p.state().equals("pending")) throw new Refused("not_pending");
        if (p.addedBy().equals(approver)) throw new Refused("same_person");
        List<TextMod.LexEntry> next = new ArrayList<>(store.activeEntries());
        TextMod.LexEntry add = new TextMod.LexEntry(p.term(), p.lang(), p.category(), p.severity(), p.match());
        if (p.replacesId() != null) {
            store.findEntry(p.replacesId()).ifPresent(old -> next.removeIf(x -> x.term().equals(old.term()) && x.lang().equals(old.lang()) && x.match().equals(old.match())));
        }
        next.add(add);
        TextMod.Result<TextMod.PreparedLexicon> r = prepareClean(next);
        if (!r.ok()) throw new Refused(r.code());
        String skeleton = TextPrep.skeleton(p.term()).text();
        if (!store.approve(proposalId, approver, skeleton, clock.instant())) throw new Refused("not_pending");
        invalidate();
    }

    /** Takes a live entry out of the list, or rejects (another person) or withdraws (the author) a pending proposal. */
    @Transactional
    public void disable(long id, boolean proposal, UUID by) {
        boolean done;
        if (proposal) {
            LexiconStore.Proposal p = store.findProposal(id).orElseThrow(() -> new Refused("not_found"));
            done = p.addedBy().equals(by) ? store.withdraw(id, by) : store.reject(id, by, clock.instant());
        } else {
            done = store.disable(id, by, clock.instant());
        }
        if (!done) throw new Refused("not_found");
        invalidate();
    }

    private static List<TextMod.LexEntry> withAll(List<TextMod.LexEntry> existing, List<NewEntry> rows) {
        List<TextMod.LexEntry> all = new ArrayList<>(existing);
        for (NewEntry e : rows) all.add(new TextMod.LexEntry(e.term(), e.lang(), e.category(), e.severity(), e.match()));
        return all;
    }

    // ───────────── the "must stay allowed" test ─────────────

    public static final int MAX_TEST_LINES = 5000, MAX_TEST_CANDIDATES = 200;

    /**
     * Checks candidate entries against the lines the reviewer pasted (names, places, ordinary sentences that must stay allowed). The lines are
     * read and thrown away: never stored, never logged. {@code collisions} are 0-based indexes. {@code conflict} is the code of
     * {@code prepareLexicon} when the candidates clash with the live list.
     */
    public TestResult test(List<NewEntry> candidates, List<String> allowed) {
        if (candidates == null || candidates.isEmpty() || candidates.size() > MAX_TEST_CANDIDATES) throw new Refused("candidates");
        if (allowed == null || allowed.size() > MAX_TEST_LINES) throw new Refused("lines");
        for (NewEntry e : candidates) {
            String bad = validateEntry(e);
            if (bad != null) throw new Refused(bad);
        }
        List<List<String>> lineTokens = new ArrayList<>(allowed.size());
        for (String line : allowed) {
            if (line != null && line.length() > TextMod.MAX_TEXT_CHARS) throw new Refused("lines");
            lineTokens.add(line == null ? List.of() : TextPrep.skeleton(line).tokens());
        }
        List<Collision> collisions = new ArrayList<>();
        for (int c = 0; c < candidates.size(); c++) {
            NewEntry e = candidates.get(c);
            TextMod.PreparedLexicon one = prepareClean(List.of(new TextMod.LexEntry(e.term(), e.lang(), e.category(), e.severity(), e.match()))).value();
            for (int l = 0; l < lineTokens.size(); l++) {
                if (!TextMod.matchLexicon(lineTokens.get(l), one, TextMod.LANGS).isEmpty()) collisions.add(new Collision(c, l));
            }
        }
        String conflict = null;
        TextMod.Result<TextMod.PreparedLexicon> whole = prepareClean(withAll(store.activeEntries(), candidates));
        if (!whole.ok()) conflict = whole.code();
        return new TestResult(collisions.isEmpty() && conflict == null, collisions, conflict);
    }
}
