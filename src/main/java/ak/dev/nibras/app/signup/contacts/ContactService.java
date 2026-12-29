package ak.dev.nibras.app.signup.contacts;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.security.crypto.Hashing;
import ak.dev.nibras.app.signup.data.SignupQueries;
import ak.dev.nibras.app.signup.rules.ContactRules;
import ak.dev.nibras.app.signup.rules.ContactRules.BudgetResult;
import ak.dev.nibras.app.signup.rules.ContactRules.NumberParser;
import ak.dev.nibras.app.signup.rules.PhoneParser;
import ak.dev.nibras.app.suggestions.api.SuggestionDtos;
import ak.dev.nibras.app.suggestions.service.AccountSuggestionService;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Finding people you know (BRIEF section 4.7, Appendix C). Phone numbers arrive as E.164 text, are turned into HMACs at once and are never stored in
 * the clear, never logged, and never sent back: a match carries the position of the number in the list that was sent.
 *
 * <p>Fail closed: when a rule cannot be checked, nobody is shown and nothing is stored.</p>
 */
@Slf4j
@Service
public class ContactService {

    private static final Pattern E164 = Pattern.compile("^\\+[1-9][0-9]{7,14}$");
    private static final int VERSION = 1;
    private static final int MAX_EDGES = 5000;
    private static final Map<String, Object> NONE = Map.of();

    private final NamedParameterJdbcTemplate jdbc;
    private final StringRedisTemplate redis;
    private final RateLimiter rateLimiter;
    private final AccountSuggestionService suggestions;
    private final MeterRegistry metrics;
    private final String pepper;
    private final NumberParser numberParser;
    private final Instant ageKnownSince;

    /** Default for {@code app.signup.age-known-since}: the day change set 038 (age groups) went live. */
    static final String DEFAULT_AGE_KNOWN_SINCE = "2026-12-29T00:00:00Z";

    /**
     * @param ageKnownSince {@code app.signup.age-known-since} (ISO-8601 instant). An account created at or after it, with no birth date
     *        (legacy e-mail registration collects none, and its age group defaults to 'adult'), cannot use contact discovery or sync: its age is unknown.
     *        Change set 038's execution time is not available to code, so this is a property; the default is the day 038 shipped.
     */
    @Autowired
    public ContactService(NamedParameterJdbcTemplate jdbc, StringRedisTemplate redis, RateLimiter rateLimiter, AccountSuggestionService suggestions,
                          MeterRegistry metrics, @Value("${app.security.contact.pepper:${app.otp.pepper:}}") String pepper,
                          NumberParser numberParser, @Value("${app.signup.age-known-since:" + DEFAULT_AGE_KNOWN_SINCE + "}") String ageKnownSince) {
        this.jdbc = jdbc; this.redis = redis; this.rateLimiter = rateLimiter; this.suggestions = suggestions; this.metrics = metrics; this.pepper = pepper;
        this.numberParser = numberParser == null ? PhoneParser.INSTANCE : numberParser;
        this.ageKnownSince = parseSince(ageKnownSince);
    }

    public ContactService(NamedParameterJdbcTemplate jdbc, StringRedisTemplate redis, RateLimiter rateLimiter, AccountSuggestionService suggestions,
                          MeterRegistry metrics, String pepper) {
        this(jdbc, redis, rateLimiter, suggestions, metrics, pepper, PhoneParser.INSTANCE, DEFAULT_AGE_KNOWN_SINCE);
    }

    static Instant parseSince(String s) {
        try { return Instant.parse(s == null ? DEFAULT_AGE_KNOWN_SINCE : s.trim()); }
        catch (RuntimeException e) { return Instant.parse(DEFAULT_AGE_KNOWN_SINCE); }
    }

    /** Birth date missing and when the account was made. Not in SignupQueries (that file is covered by the SQL harness). Params: me. */
    static final String AGE_EVIDENCE = """
            SELECT birth_date IS NULL AS no_birth, created_at FROM users WHERE id = CAST(:me AS uuid) AND deleted_at IS NULL
            """;

    /** True when this account has no birth date and was created on/after {@code ageKnownSince}: its age cannot be known, so it is treated as a possible minor. */
    boolean ageUnknown(UUID me) {
        List<Map<String, Object>> rows = jdbc.queryForList(AGE_EVIDENCE, Map.of("me", me.toString()));
        if (rows.isEmpty()) return true;                                   // cannot check: fail closed
        return ageUnknown(rows.get(0).get("no_birth"), rows.get(0).get("created_at"), ageKnownSince);
    }

    static boolean ageUnknown(Object noBirth, Object createdAt, Instant since) {
        if (!Boolean.TRUE.equals(noBirth)) return false;
        Instant at = createdAt instanceof java.sql.Timestamp t ? t.toInstant() : createdAt instanceof java.time.LocalDateTime l ? l.atZone(java.time.ZoneId.systemDefault()).toInstant()
                : createdAt instanceof java.time.OffsetDateTime o ? o.toInstant() : null;
        return at == null || !at.isBefore(since);
    }

    public record Status(boolean syncEnabled, boolean notifyJoined, String discoverableBy, Instant syncedAt, String ageGroup, boolean canSync, boolean hasPhone) {}
    public record Match(int uploadIndex, UUID userId, SuggestionDtos.Account card) {}
    public record MatchResult(List<Match> matches, long allowed, String why) {}

    private static AppException minor() {
        return new AppException("Contact features aren't available for this account.", HttpStatus.BAD_REQUEST, "CONTACTS_MINOR");
    }

    private Map<String, Object> facts(UUID me) {
        List<Map<String, Object>> rows = jdbc.queryForList(SignupQueries.K1_STATUS, Map.of("me", me.toString()));
        if (rows.isEmpty()) throw new AppException("Sign in again.", HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED");
        return rows.get(0);
    }

    public Status status(UUID me) {
        Map<String, Object> f = facts(me);
        boolean adult = "adult".equals(f.get("age_group")) && !ageUnknown(me);
        Object at = f.get("contacts_synced_at");
        return new Status(Boolean.TRUE.equals(f.get("contacts_sync_enabled")), Boolean.TRUE.equals(f.get("notify_contact_joined")),
                (String) f.get("discoverable_by_phone"), at instanceof java.sql.Timestamp t ? t.toInstant() : null,
                (String) f.get("age_group"), adult, Boolean.TRUE.equals(f.get("has_phone")));
    }

    /** The three contact switches. A minor can only keep everything off. */
    public void consent(UUID me, boolean sync, boolean notify, String discoverableBy) {
        ContactRules.Discoverability d = ContactRules.Discoverability.fromWire(discoverableBy);
        if (d == null) throw new AppException("Please choose who can find you.", HttpStatus.BAD_REQUEST, "CONTACTS_INVALID");
        // Age unknown (e-mail registration, no birth date): treated like a minor, so only "nobody" and everything off is accepted.
        if ((sync || notify || d != ContactRules.Discoverability.NOBODY) && ageUnknown(me)) throw minor();
        List<Map<String, Object>> rows = jdbc.queryForList(SignupQueries.K2_CONSENT, new MapSqlParameterSource()
                .addValue("me", me.toString()).addValue("sync", sync).addValue("notify", notify).addValue("disc", d.wire()));
        if (rows.isEmpty()) throw minor();
        metrics.counter("contacts.consent", "sync", Boolean.toString(sync)).increment();
    }

    private String hmac(String e164) { return Hashing.hmacSha256Hex(e164, pepper); }

    /**
     * Reserves {@code n} numbers of today's budget with one atomic INCRBY and returns what was already used BEFORE this reservation. Two parallel
     * uploads therefore cannot both see the same remaining budget. Fail closed: an unreadable counter means "budget used".
     */
    long reserveUploaded(UUID me, long n) {
        if (n <= 0) return 0;
        try {
            Long total = redis.opsForValue().increment("ct:up:" + me, n);
            if (total == null) return Long.MAX_VALUE / 4;
            if (total == n) redis.expire("ct:up:" + me, Duration.ofHours(24));
            return Math.max(0, total - n);
        } catch (RuntimeException e) { return Long.MAX_VALUE / 4; }
    }

    /** Gives back the part of a reservation that was not used (refused or beyond the allowed number). */
    void releaseUploaded(UUID me, long n) {
        if (n <= 0) return;
        try {
            Long total = redis.opsForValue().increment("ct:up:" + me, -n);
            if (total != null && total < 0) redis.delete("ct:up:" + me);   // the key had expired: do not leave a negative balance without expiry
        } catch (RuntimeException ignored) { /* a reservation that is not given back only makes the cap stricter */ }
    }

    /**
     * Which of these numbers belong to people the viewer may be shown. {@code offset} is where this batch starts in the whole upload, so the
     * returned {@code uploadIndex} counts from the start of the upload.
     */
    public MatchResult match(UUID me, List<String> numbers, int offset, boolean storeEdges) {
        Map<String, Object> f = facts(me);
        if (!"adult".equals(f.get("age_group")) || ageUnknown(me)) return new MatchResult(List.of(), 0, "minor");
        List<String> list = numbers == null ? List.of() : numbers.size() > ContactRules.BUDGET.MAX_PER_REQUEST ? numbers.subList(0, ContactRules.BUDGET.MAX_PER_REQUEST) : numbers;
        List<String> valid = list.stream().filter(x -> x != null && E164.matcher(x).matches()).distinct().toList();
        boolean flagged = !jdbc.queryForList(SignupQueries.K3_FLAGGED, Map.of("me", me.toString())).isEmpty();
        if (!flagged && ContactRules.looksLikeEnumeration(valid)) {
            jdbc.queryForList(SignupQueries.C14_FLAG_UPLOADER, Map.of("me", me.toString(), "reason", "sequential_numbers"));
            metrics.counter("contacts.flagged").increment();
            flagged = true;
        }
        double ageHours = ((Number) f.get("age_hours")).doubleValue();
        // Reserve the whole batch first (atomic), decide on the count from before our own reservation, then give back what was not allowed.
        long reserved = flagged ? 0 : valid.size();
        long usedBefore = reserveUploaded(me, reserved);
        BudgetResult budget = ContactRules.uploadBudget(new ContactRules.BudgetInput(ageHours, usedBefore, valid.size(), flagged));
        releaseUploaded(me, reserved - Math.max(0, budget.allowed()));
        if (budget.allowed() <= 0) return new MatchResult(List.of(), 0, budget.why().wire());
        // Only the first `allowed` numbers are looked up; positions are kept so the phone can map a match back to its contact.
        List<String> hm = new ArrayList<>(list.size());
        long left = budget.allowed();
        for (String x : list) {
            if (x != null && E164.matcher(x).matches() && left > 0) { hm.add(hmac(x)); left--; } else hm.add("");
        }
        String joined = String.join(",", hm);
        List<Map<String, Object>> rows = jdbc.queryForList(SignupQueries.C7_MATCH, new MapSqlParameterSource()
                .addValue("me", me.toString()).addValue("hmacs", joined).addValue("version", VERSION).addValue("n", ContactRules.BUDGET.MAX_PER_REQUEST));
        if (storeEdges) {
            jdbc.queryForList(SignupQueries.C8_SAVE_EDGES, new MapSqlParameterSource().addValue("me", me.toString())
                    .addValue("hmacs", String.join(",", new LinkedHashSet<>(hm.stream().filter(h -> !h.isEmpty()).toList())))
                    .addValue("version", VERSION).addValue("max_edges", MAX_EDGES));
        }
        jdbc.update(SignupQueries.K4_TOUCH_SYNCED, Map.of("me", me.toString()));
        Map<UUID, Integer> idx = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) idx.putIfAbsent((UUID) r.get("candidate_id"), ((Number) r.get("upload_index")).intValue());
        Map<UUID, SuggestionDtos.Account> cards = new LinkedHashMap<>();
        for (SuggestionDtos.Account a : suggestions.contactCards(me, new ArrayList<>(idx.keySet()))) cards.put(a.id(), a);
        List<Match> out = new ArrayList<>();
        for (Map.Entry<UUID, Integer> e : idx.entrySet()) {
            SuggestionDtos.Account card = cards.get(e.getKey());
            if (card != null) out.add(new Match(offset + e.getValue(), e.getKey(), card));
        }
        metrics.counter("contacts.matched").increment(out.size());
        return new MatchResult(out, budget.allowed(), budget.why().wire());
    }

    /** Store numbers only (HMACs), when the person turned sync on and asked to be told or chose "mutual". */
    public int storeEdges(UUID me, List<String> numbers) {
        if (ageUnknown(me)) return 0;
        List<String> hm = (numbers == null ? List.<String>of() : numbers).stream()
                .filter(x -> x != null && E164.matcher(x).matches()).limit(ContactRules.BUDGET.MAX_PER_REQUEST).map(this::hmac).distinct().toList();
        if (hm.isEmpty()) return 0;
        return jdbc.queryForList(SignupQueries.C8_SAVE_EDGES, new MapSqlParameterSource().addValue("me", me.toString())
                .addValue("hmacs", String.join(",", hm)).addValue("version", VERSION).addValue("max_edges", MAX_EDGES)).size();
    }

    /** One number typed by hand (web). 20 a day. The answer never says why nobody was found. */
    public List<SuggestionDtos.Account> lookup(UUID me, String phone, String region) {
        rateLimiter.check("contacts-lookup", me, 20, Duration.ofHours(24));
        ak.dev.nibras.app.signup.rules.ContactRules.ParsedNumber p = numberParser.parse(phone, region);
        if (p == null || !p.mobile()) return List.of();
        MatchResult r = match(me, List.of(p.e164()), 0, false);
        return r.matches().stream().map(Match::card).toList();
    }

    /** "Disconnect and delete": every stored number, the older client-hashed uploads, and the switches. */
    @Transactional
    public long disconnect(UUID me) {
        Map<String, Object> r = jdbc.queryForMap(SignupQueries.C10_DISCONNECT, Map.of("me", me.toString()));
        jdbc.update(SignupQueries.K6_DELETE_LEGACY_HASHES, Map.of("me", me.toString()));
        try { redis.delete("ct:up:" + me); } catch (RuntimeException ignored) { /* expires by itself */ }
        metrics.counter("contacts.disconnected").increment();
        return ((Number) r.get("edges_deleted")).longValue();
    }
}
