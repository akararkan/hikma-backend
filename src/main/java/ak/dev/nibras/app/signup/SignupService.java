package ak.dev.nibras.app.signup;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.security.crypto.Hashing;
import ak.dev.nibras.app.security.crypto.SecretCipher;
import ak.dev.nibras.app.signup.data.SignupQueries;
import ak.dev.nibras.app.signup.rules.PhoneParser;
import ak.dev.nibras.app.signup.rules.ContactRules.ParsedNumber;
import ak.dev.nibras.app.signup.rules.SignupRules;
import ak.dev.nibras.app.signup.rules.SignupRules.Result;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Phone sign-up, steps 1–6 (docs/signup/API.md). No account row exists before {@link #complete}; until then everything lives in
 * {@code signup_sessions}. The server decides age group, discoverability default, username rules and limits.
 *
 * <p>Nothing in this class logs or puts into an error message a phone number, a code, a birth date or a password.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SignupService {

    private final NamedParameterJdbcTemplate jdbc;
    private final SignupOtpService otp;
    private final SignupProperties props;
    private final SecretCipher cipher;
    private final PasswordEncoder passwordEncoder;
    private final UserRepository userRepository;
    private final ApplicationEventPublisher events;
    private final MeterRegistry metrics;
    private final ak.dev.nibras.app.signup.rules.ContactRules.NumberParser numberParser;
    /** Text moderation v2 (optional): checks the typed names before they are kept. Absent or mode off = nothing changes. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.moderation.text.service.ProfileTextGate textGate;

    // ── results ──────────────────────────────────────────────────────────────────────────────────────────────────
    public record Started(long resendAfterMs, String devCode) {}
    public record Verified(boolean accountExists, String sessionId, String resumeStep, Instant expiresAt) {}
    public record SessionView(String resumeStep, String first, String last, String username, Instant expiresAt) {}
    public record Unavailable(String username, String why) {}
    public record Availability(List<Unavailable> unavailable, List<String> suggestions) {}
    public record Held(String username, Instant expiresAt) {}
    public record Birthday(boolean blocked, String ageGroup) {}
    public record Completed(UUID userId, String ageGroup) {}

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────────────────
    static AppException bad(String code, String message, Map<String, Object> details) {
        return new AppException(message, HttpStatus.BAD_REQUEST, code, null, details);
    }
    static AppException gone() {
        return new AppException("This sign-up has expired. Please start again.", HttpStatus.GONE, "SIGNUP_SESSION_EXPIRED");
    }
    static AppException blocked() {
        return new AppException("You can't create an account yet.", HttpStatus.FORBIDDEN, "SIGNUP_BLOCKED");
    }
    static AppException order() {
        return new AppException("Please finish the earlier step first.", HttpStatus.CONFLICT, "SIGNUP_STEP_ORDER");
    }

    private ParsedNumber parseOrThrow(String phone, String region) {
        ParsedNumber p = numberParser.parse(phone, region);
        if (p == null) throw bad("SIGNUP_PHONE_INVALID", "That phone number doesn't look right.", Map.of("code", "invalid"));
        if (!p.mobile()) throw bad("SIGNUP_PHONE_INVALID", "Please use a mobile number.", Map.of("code", "not_mobile"));
        return p;
    }

    static String deviceHash(String device, String pepper) {
        return Hashing.hmacSha256Hex("device:" + device, pepper);
    }

    private UUID parseSid(String sid) {
        try { return UUID.fromString(sid); } catch (RuntimeException e) { throw gone(); }
    }

    private Map<String, Object> session(UUID sid) {
        List<Map<String, Object>> rows = jdbc.queryForList(SignupQueries.S1_SESSION, Map.of("sid", sid.toString()));
        if (rows.isEmpty()) throw gone();
        return rows.get(0);
    }

    private static String resumeOf(Map<String, Object> s) {
        if (s.get("first_name") == null) return "name";
        if (!Boolean.TRUE.equals(s.get("has_birth"))) return "birthday";
        if (s.get("username") == null) return "username";
        return "secure";
    }

    private static Instant instant(Object o) {
        return o instanceof Timestamp t ? t.toInstant() : o instanceof java.time.OffsetDateTime d ? d.toInstant() : Instant.now();
    }

    // ── step 1: phone ───────────────────────────────────────────────────────────────────────────────────────────
    /** Same answer for a known and an unknown number. */
    public Started start(String phone, String region, String device, String ip) {
        ParsedNumber p = parseOrThrow(phone, region);
        String numberRegion = PhoneParser.regionOf(p.e164());
        try {
            SignupOtpService.Sent sent = otp.request(p.e164(), numberRegion == null ? "XX" : numberRegion, ip, deviceHash(device, otp.pepper()));
            return new Started(sent.resendAfterMs(), sent.devCode());
        } catch (SignupOtpService.Refused r) {
            if ("country".equals(r.why())) {
                throw new AppException("Sign-up isn't available for this number yet.", HttpStatus.BAD_REQUEST, "SIGNUP_COUNTRY_UNSUPPORTED");
            }
            if ("unavailable".equals(r.why())) {
                throw new AppException("We can't send a code right now. Please try again later.", HttpStatus.SERVICE_UNAVAILABLE, "SIGNUP_UNAVAILABLE");
            }
            Map<String, Object> d = new java.util.HashMap<>();
            d.put("why", r.why());
            if (r.retryAfterMs() != null) d.put("retryAfterMs", r.retryAfterMs());
            throw new AppException("Please wait a little before asking for another code.", HttpStatus.TOO_MANY_REQUESTS, "SIGNUP_RATE_LIMITED", null, d);
        }
    }

    // ── step 2: code ────────────────────────────────────────────────────────────────────────────────────────────
    @Transactional
    public Verified verify(String phone, String region, String code, String device) {
        ParsedNumber p = parseOrThrow(phone, region);
        String numberRegion = PhoneParser.regionOf(p.e164());
        SignupOtpService.Check c = otp.check(p.e164(), code, numberRegion);
        switch (c) {
            case LOCKED -> throw new AppException("Too many wrong codes. Please try again later.", HttpStatus.TOO_MANY_REQUESTS,
                    "SIGNUP_RATE_LIMITED", null, Map.of("why", "locked"));
            case EXPIRED -> throw bad("SIGNUP_CODE_INVALID", "That code has expired. Please ask for a new one.", Map.of("attemptsLeft", 0, "reason", "expired"));
            case WRONG -> throw bad("SIGNUP_CODE_INVALID", "That code isn't right.", Map.of("attemptsLeft", otp.attemptsLeft(p.e164()), "reason", "wrong"));
            case OK -> { }
        }
        String hmac = otp.numberHmac(p.e164());
        MapSqlParameterSource ps = new MapSqlParameterSource()
                .addValue("phone_hmac", hmac).addValue("version", 1)
                .addValue("phone_enc", cipher.encrypt(p.e164()).getBytes(StandardCharsets.UTF_8))
                .addValue("device_hash", deviceHash(device, otp.pepper()));
        Map<String, Object> r = jdbc.queryForMap(SignupQueries.C1_START_SESSION, ps);
        if (Boolean.TRUE.equals(r.get("cooling_down"))) throw blocked();
        if (Boolean.TRUE.equals(r.get("account_exists"))) return new Verified(true, null, null, null);
        metrics.counter("signup.step", "step", "otp").increment();
        return new Verified(false, String.valueOf(r.get("session_id")), "name", instant(r.get("expires_at")));
    }

    // ── session ─────────────────────────────────────────────────────────────────────────────────────────────────
    public SessionView view(String sid) {
        Map<String, Object> s = session(parseSid(sid));
        return new SessionView(resumeOf(s), (String) s.get("first_name"), (String) s.get("last_name"), (String) s.get("username"), instant(s.get("expires_at")));
    }

    public void discard(String sid) {
        jdbc.update(SignupQueries.S5_DELETE_SESSION, Map.of("sid", parseSid(sid).toString()));
    }

    // ── step 3: name ────────────────────────────────────────────────────────────────────────────────────────────
    public SignupRules.Names saveName(String sid, String first, String last) {
        UUID id = parseSid(sid);
        Result<SignupRules.Names> r = SignupRules.validateNames(first, last);
        if (!r.ok()) throw bad("SIGNUP_NAME_INVALID", "Please check your name.", Map.of("code", r.code()));
        SignupRules.Names n = r.value();
        if (textGate != null) {
            textGate.checkAnonymousName("display_name", id.toString(), n.first());
            textGate.checkAnonymousName("display_name", id.toString(), n.last());
        }
        List<Map<String, Object>> rows = jdbc.queryForList(SignupQueries.S2_SAVE_NAME, new MapSqlParameterSource()
                .addValue("sid", id.toString()).addValue("first", n.first()).addValue("last", n.last() == null || n.last().isEmpty() ? null : n.last())
                .addValue("idle", props.getSessionIdleMinutes()));
        if (rows.isEmpty()) throw gone();
        metrics.counter("signup.step", "step", "name").increment();
        return n;
    }

    // ── step 4: birthday ────────────────────────────────────────────────────────────────────────────────────────
    @Transactional
    public Birthday saveBirthday(String sid, String birthDate) {
        UUID id = parseSid(sid);
        Map<String, Object> s = session(id);
        if (s.get("first_name") == null) throw order();
        String today = LocalDate.now(ZoneOffset.UTC).toString();
        Result<SignupRules.AgeInfo> r = SignupRules.checkBirthDate(birthDate, today);
        if (!r.ok()) {
            if ("too_young".equals(r.code())) {
                Instant until = Instant.now().plus(Duration.ofHours(props.getUnderageCooldownHours()));
                jdbc.queryForList(SignupQueries.C5_UNDERAGE_BLOCK, Map.of("sid", id.toString(), "until", until.toString()));
                metrics.counter("signup.underage").increment();
                return new Birthday(true, null);
            }
            throw bad("SIGNUP_BIRTHDATE_INVALID", "Please check your birthday.", Map.of("code", r.code()));
        }
        List<Map<String, Object>> rows = jdbc.queryForList(SignupQueries.S3_SAVE_BIRTH,
                Map.of("sid", id.toString(), "birth", birthDate, "idle", props.getSessionIdleMinutes()));
        if (rows.isEmpty()) throw gone();
        metrics.counter("signup.step", "step", "birthday").increment();
        return new Birthday(false, r.value().ageGroup().wire());
    }

    // ── step 5: username ────────────────────────────────────────────────────────────────────────────────────────
    public Availability check(String sid, List<String> candidates) {
        UUID id = parseSid(sid);
        Long wait = otp.usernameCheckRetryAfterMs(id.toString());
        if (wait != null) {
            throw new AppException("Please wait a little before checking more usernames.", HttpStatus.TOO_MANY_REQUESTS, "SIGNUP_RATE_LIMITED", null,
                    Map.of("why", "username_checks", "retryAfterMs", wait));
        }
        Map<String, Object> s = session(id);
        List<String> clean = new ArrayList<>();
        List<Unavailable> out = new ArrayList<>();
        for (String raw : candidates == null ? List.<String>of() : candidates.stream().limit(7).toList()) {
            String u = SignupRules.normalizeUsername(raw);
            Result<String> v = SignupRules.validateUsername(u);
            if (v.ok()) clean.add(u); else out.add(new Unavailable(u, "invalid"));
        }
        if (!clean.isEmpty()) {
            for (Map<String, Object> row : jdbc.queryForList(SignupQueries.C2_AVAILABILITY,
                    Map.of("sid", id.toString(), "usernames", String.join(",", clean)))) {
                out.add(new Unavailable((String) row.get("username"), (String) row.get("why")));
            }
        }
        List<String> suggestions = List.of();
        String first = (String) s.get("first_name");
        if (first != null) {
            List<String> pool = SignupRules.usernameCandidates(first, (String) s.get("last_name"), new java.security.SecureRandom()::nextDouble, 14);
            suggestions = free(id, pool).stream().limit(6).toList();
        }
        return new Availability(out, suggestions);
    }

    private List<String> free(UUID sid, List<String> pool) {
        if (pool.isEmpty()) return List.of();
        Set<String> taken = new java.util.HashSet<>();
        for (Map<String, Object> row : jdbc.queryForList(SignupQueries.C2_AVAILABILITY, Map.of("sid", sid.toString(), "usernames", String.join(",", pool)))) {
            taken.add((String) row.get("username"));
        }
        return pool.stream().filter(u -> !taken.contains(u)).toList();
    }

    @Transactional
    public Held holdUsername(String sid, String raw) {
        UUID id = parseSid(sid);
        Map<String, Object> s = session(id);
        if (!Boolean.TRUE.equals(s.get("has_birth"))) throw order();
        String u = SignupRules.normalizeUsername(raw);
        Result<String> v = SignupRules.validateUsername(u);
        if (!v.ok()) throw bad("SIGNUP_USERNAME_INVALID", "That username can't be used.", Map.of("code", v.code()));
        if (textGate != null) textGate.checkAnonymousName("username", id.toString(), u);
        jdbc.update(SignupQueries.C3A_RELEASE, Map.of("sid", id.toString(), "username", u));
        List<Map<String, Object>> held = jdbc.queryForList(SignupQueries.C3B_RESERVE, Map.of("sid", id.toString(), "username", u));
        if (held.isEmpty()) throw new AppException("That username isn't available.", HttpStatus.CONFLICT, "SIGNUP_USERNAME_UNAVAILABLE");
        jdbc.queryForList(SignupQueries.S4_SET_USERNAME, Map.of("sid", id.toString(), "username", u, "idle", props.getSessionIdleMinutes()));
        metrics.counter("signup.step", "step", "username").increment();
        return new Held(u, instant(held.get(0).get("expires_at")));
    }

    // ── step 6: password → the account ──────────────────────────────────────────────────────────────────────────
    public Completed complete(String sid, String password, String locale) {
        UUID id = parseSid(sid);
        Map<String, Object> s = session(id);
        if (!"secure".equals(resumeOf(s))) throw order();
        String phoneDigits = "";
        try {
            phoneDigits = cipher.decrypt(new String((byte[]) s.get("phone_enc"), StandardCharsets.UTF_8)).replaceAll("[^0-9]", "");
        } catch (RuntimeException ignored) { /* the check below simply has no digits to compare */ }
        List<String> names = new ArrayList<>();
        names.add((String) s.get("first_name"));
        if (s.get("last_name") != null) names.add((String) s.get("last_name"));
        Result<Boolean> pw = SignupRules.validatePassword(password,
                new SignupRules.PasswordContext((String) s.get("username"), phoneDigits, names, CommonPasswords.SET));
        if (!pw.ok()) throw bad("SIGNUP_PASSWORD_INVALID", "Please choose a different password.", Map.of("code", pw.code()));

        String lang = switch (locale == null ? "en" : locale.toLowerCase(Locale.ROOT)) { case "ar" -> "AR"; case "ckb", "kmr", "ku" -> "CKB"; default -> "EN"; };
        String today = LocalDate.now(ZoneOffset.UTC).toString();
        MapSqlParameterSource ps = new MapSqlParameterSource()
                .addValue("sid", id.toString()).addValue("today", today).addValue("locale", lang)
                .addValue("adult_default", props.getAdultDiscoverDefault())
                .addValue("name_search_key", SignupRules.nameSearchKey(s.get("first_name") + (s.get("last_name") == null ? "" : " " + s.get("last_name"))))
                .addValue("password_hash", passwordEncoder.encode(SignupRules.normalizePassword(password)));
        List<Map<String, Object>> rows;
        try {
            rows = jdbc.queryForList(SignupQueries.C4_CREATE_ACCOUNT, ps);
        } catch (DuplicateKeyException dup) {
            String m = String.valueOf(dup.getMostSpecificCause().getMessage());
            if (m.contains("phone_hmac")) throw new AppException("This number already has an account.", HttpStatus.CONFLICT, "SIGNUP_PHONE_TAKEN");
            throw new AppException("That username isn't available any more.", HttpStatus.CONFLICT, "SIGNUP_USERNAME_UNAVAILABLE");
        }
        if (rows.isEmpty()) {
            // The statement did nothing: the hold ran out, or the session ended. The session (if still there) is kept.
            if (jdbc.queryForList(SignupQueries.S1_SESSION, Map.of("sid", id.toString())).isEmpty()) throw gone();
            throw new AppException("That username isn't available any more.", HttpStatus.CONFLICT, "SIGNUP_USERNAME_UNAVAILABLE");
        }
        UUID userId = (UUID) rows.get(0).get("user_id");
        metrics.counter("signup.completed").increment();
        events.publishEvent(new SignupCompletedEvent(userId));
        return new Completed(userId, (String) rows.get(0).get("age_group"));
    }

    /** Loads the new account for the token pair. */
    public User account(UUID id) { return userRepository.findById(id).orElseThrow(); }
}
