package ak.dev.nibras.app.moderation.text.api;

import ak.dev.nibras.app.admin.support.AdminAuditor;
import ak.dev.nibras.app.audit.enums.AuditOperation;
import ak.dev.nibras.app.moderation.text.config.TextModProperties;
import ak.dev.nibras.app.moderation.text.config.TextModRoles;
import ak.dev.nibras.app.moderation.text.rules.TextMod;
import ak.dev.nibras.app.moderation.text.service.LexiconService;
import ak.dev.nibras.app.moderation.text.service.TextAccess;
import ak.dev.nibras.app.moderation.text.service.TextAppealService;
import ak.dev.nibras.app.moderation.text.service.TextConfigService;
import ak.dev.nibras.app.moderation.text.service.TextHasher;
import ak.dev.nibras.app.moderation.text.service.TextModel;
import ak.dev.nibras.app.moderation.text.service.TextReviewService;
import ak.dev.nibras.app.moderation.text.store.AppealStore;
import ak.dev.nibras.app.moderation.text.store.ConfigStore;
import ak.dev.nibras.app.moderation.text.store.DecisionStore;
import ak.dev.nibras.app.moderation.text.store.LexiconStore;
import ak.dev.nibras.app.moderation.text.store.ReviewStore;
import ak.dev.nibras.app.security.SecurityUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The reviewer and lead tools of text moderation v2 (docs/moderation/DESIGN.md section 6). The chain already requires ADMIN on
 * {@code /api/v1/admin/**}; on top of that the named allow-lists of {@link TextModRoles} decide who may review, who may lead and who may see child
 * safety (an empty list means every ADMIN, there is no extra role). Every change goes through {@link AdminAuditor} WITHOUT any text or word:
 * entry ids, categories and numbers only. Counts only in the statistics.
 */
@RestController
@RequestMapping("/api/v1/admin/moderation/text")
@PreAuthorize("hasRole('ADMIN')")
public class AdminTextModerationController {

    private static final String RES = "TEXT_MODERATION";

    private final TextModRoles roles;
    private final TextReviewService reviews;
    private final TextAppealService appeals;
    private final LexiconService lexicon;
    private final TextConfigService config;
    private final DecisionStore decisions;
    private final ReviewStore reviewStore;
    private final AppealStore appealStore;
    private final LexiconStore lexiconStore;
    private final ConfigStore configStore;
    private final TextModel model;
    private final TextHasher hasher;
    private final TextModProperties props;
    private final AdminAuditor auditor;
    private final ObjectMapper mapper;
    private final Clock clock = Clock.systemUTC();

    public AdminTextModerationController(TextModRoles roles, TextReviewService reviews, TextAppealService appeals, LexiconService lexicon, TextConfigService config,
                                         DecisionStore decisions, ReviewStore reviewStore, AppealStore appealStore, LexiconStore lexiconStore, ConfigStore configStore,
                                         TextModel model, TextHasher hasher, TextModProperties props, AdminAuditor auditor, ObjectMapper mapper) {
        this.roles = roles;
        this.reviews = reviews;
        this.appeals = appeals;
        this.lexicon = lexicon;
        this.config = config;
        this.decisions = decisions;
        this.reviewStore = reviewStore;
        this.appealStore = appealStore;
        this.lexiconStore = lexiconStore;
        this.configStore = configStore;
        this.model = model;
        this.hasher = hasher;
        this.props = props;
        this.auditor = auditor;
        this.mapper = mapper;
    }

    // ───────────── who may do what ─────────────

    TextAccess access(Authentication auth) {
        Set<String> langs = new HashSet<>();
        for (String l : TextMod.LANGS) if (roles.reviewer(auth, l)) langs.add(l);
        boolean all = langs.containsAll(TextMod.LANGS);
        return new TextAccess(all ? null : langs, roles.anyReviewer(auth), roles.lead(auth), roles.childSafety(auth));
    }

    private static <T> ResponseEntity<T> ok(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    private static ResponseEntity<Map<String, Object>> fail(HttpStatus status, String code, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("errorCode", code);
        m.put("message", message);
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(m);
    }

    private void audit(AuditOperation op, UUID id, String action, String detail) {
        auditor.record(op, RES, id, action, detail);
    }

    // ───────────── status and statistics (every admin) ─────────────

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> status(Authentication auth) {
        TextAccess a = access(auth);
        TextConfigService.View v = config.view();
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> abilities = new LinkedHashMap<>();
        abilities.put("review", a.review());
        abilities.put("lead", a.lead());
        abilities.put("childSafety", a.childSafety());
        out.put("abilities", abilities);
        Map<String, Object> modes = new LinkedHashMap<>();
        for (String s : TextMod.SURFACES) modes.put(s, v.surface(s).mode());
        out.put("modes", modes);
        boolean ready = false;
        try {
            ready = model.ready();
        } catch (RuntimeException ignored) {
            // not ready
        }
        out.put("modelReady", ready);
        out.put("configVersion", v.snapshot().version());
        Instant now = clock.instant();
        Map<String, Object> queue = new LinkedHashMap<>();
        for (int p = 1; p <= 3; p++) queue.put("p" + p, Map.of("count", 0, "oldestMinutes", 0));
        for (ReviewStore.QueueAge q : reviewStore.queueAges(now)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("count", q.count());
            m.put("oldestMinutes", q.oldestMinutes());
            queue.put("p" + q.priority(), m);
        }
        out.put("queue", queue);
        long[] open = appealStore.openCountAndOldestMinutes(now);
        out.put("appealsOpen", open[0]);
        out.put("appealsOldestMinutes", open[0] == 0 ? null : open[1]);
        List<Map<String, Object>> overturn = new ArrayList<>();
        for (AppealStore.LangStat s : appealStore.overturnByLang(now.minus(90, ChronoUnit.DAYS))) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("lang", s.lang());
            m.put("appeals", s.appeals());
            m.put("overturned", s.overturned());
            overturn.add(m);
        }
        out.put("overturn", overturn);
        Map<String, Object> lex = new LinkedHashMap<>();
        lex.put("size", lexicon.current().size());
        lex.put("refused", lexicon.lastRefusal().map(r -> r.code()).orElse(null));
        out.put("lexicon", lex);
        out.put("supportCardEnabled", props.isSupportCardEnabled());
        out.put("hashKeyEphemeral", hasher.ephemeral());
        return ok(out);
    }

    @GetMapping("/stats")
    public ResponseEntity<Map<String, Object>> stats(@RequestParam(value = "weeks", defaultValue = "8") int weeks) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (DecisionStore.StatRow r : decisions.stats(weeks)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("week", r.week());
            m.put("lang", r.lang());
            m.put("action", r.action().equals("escalate") ? "block" : r.action());
            m.put("surface", r.surface());
            m.put("count", r.count());
            rows.add(m);
        }
        return ok(Map.of("rows", rows));
    }

    // ───────────── the review queue ─────────────

    @GetMapping("/queue")
    @PreAuthorize("hasRole('ADMIN') and (@textModRoles.anyReviewer(authentication) or @textModRoles.childSafety(authentication))")
    public ResponseEntity<Map<String, Object>> queue(Authentication auth, @RequestParam(value = "lang", required = false) String lang,
                                                     @RequestParam(value = "priority", required = false) Integer priority,
                                                     @RequestParam(value = "cursor", required = false) String cursor,
                                                     @RequestParam(value = "limit", defaultValue = "20") int limit) {
        TextReviewService.QueuePage page = reviews.queue(access(auth), lang, priority, cursor, limit);
        List<Map<String, Object>> items = new ArrayList<>();
        for (TextReviewService.QueueItem q : page.items()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", q.id());
            m.put("priority", q.priority());
            m.put("lang", q.lang());
            m.put("surface", q.surface());
            m.put("action", q.action());
            m.put("createdAt", q.createdAt().toString());
            if (q.noPreview()) m.put("noPreview", true);
            else m.put("text", q.text());
            Map<String, Object> sig = new LinkedHashMap<>();
            sig.put("scoreBucket", q.scoreBucket());
            sig.put("category", q.category());
            sig.put("guardVerdict", q.guardVerdict());
            m.put("signals", sig);
            if (q.legalHold()) m.put("legalHold", true);
            items.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("nextCursor", page.nextCursor());
        return ok(out);
    }

    public record Resolve(String result, String note) {
    }

    @PostMapping("/queue/{id}/resolve")
    @PreAuthorize("hasRole('ADMIN') and (@textModRoles.anyReviewer(authentication) or @textModRoles.childSafety(authentication))")
    public ResponseEntity<Map<String, Object>> resolve(Authentication auth, @PathVariable("id") String id, @RequestBody(required = false) Resolve body) {
        long n = parseId(id);
        UUID me = SecurityUtils.requireCurrentUserId();
        UUID decision = reviews.decisionOf(n);
        reviews.resolve(n, body == null ? null : body.result(), body == null ? null : body.note(), me, access(auth));
        audit(AuditOperation.UPDATE, decision, "TEXT_MOD_REVIEW_RESOLVE", "result=" + body.result() + (body.note() == null || body.note().isBlank() ? "" : ", note=yes"));
        return ok(Map.of("ok", true));
    }

    public record Hold(boolean hold) {
    }

    /** Child-safety allow-list only: keep one text copy past 30 days because the lawyer says a report must be kept. */
    @PostMapping("/queue/{id}/legal-hold")
    @PreAuthorize("hasRole('ADMIN') and @textModRoles.childSafety(authentication)")
    public ResponseEntity<Map<String, Object>> legalHold(Authentication auth, @PathVariable("id") String id, @RequestBody Hold body) {
        long n = parseId(id);
        reviews.legalHold(n, body.hold(), access(auth));
        audit(AuditOperation.UPDATE, reviews.decisionOf(n), "TEXT_MOD_LEGAL_HOLD", "hold=" + body.hold());
        return ok(Map.of("ok", true));
    }

    // ───────────── appeals ─────────────

    @GetMapping("/appeals")
    @PreAuthorize("hasRole('ADMIN') and @textModRoles.anyReviewer(authentication)")
    public ResponseEntity<Map<String, Object>> appeals(Authentication auth, @RequestParam(value = "lang", required = false) String lang,
                                                      @RequestParam(value = "cursor", required = false) String cursor,
                                                      @RequestParam(value = "limit", defaultValue = "20") int limit) {
        UUID me = SecurityUtils.requireCurrentUserId();
        TextAppealService.OpenAppeals page = appeals.open(access(auth), me, cursor, lang, limit);
        List<Map<String, Object>> items = new ArrayList<>();
        for (TextAppealService.OpenAppeal a : page.items()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("appealId", a.appealId());
            m.put("decisionId", a.decisionId());
            m.put("surface", a.surface());
            m.put("lang", a.lang());
            m.put("createdAt", a.createdAt().toString());
            m.put("originalAction", a.originalAction());
            m.put("note", a.note());
            if (a.noPreview()) m.put("noPreview", true);
            else m.put("text", a.text());
            m.put("firstReviewerIsMe", a.firstReviewerIsMe());
            items.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("nextCursor", page.nextCursor());
        return ok(out);
    }

    @PostMapping("/appeals/{id}/resolve")
    @PreAuthorize("hasRole('ADMIN') and @textModRoles.anyReviewer(authentication)")
    public ResponseEntity<Map<String, Object>> resolveAppeal(Authentication auth, @PathVariable("id") String id, @RequestBody(required = false) Resolve body) {
        long n = parseId(id);
        UUID me = SecurityUtils.requireCurrentUserId();
        appeals.resolve(n, body == null ? null : body.result(), body == null ? null : body.note(), me, access(auth));
        audit(AuditOperation.UPDATE, null, "TEXT_MOD_APPEAL_RESOLVE", "appeal=" + n + ", result=" + body.result());
        return ok(Map.of("ok", true));
    }

    // ───────────── the word list (leads; the author may not approve) ─────────────

    @GetMapping("/lexicon")
    @PreAuthorize("hasRole('ADMIN') and @textModRoles.lead(authentication)")
    public ResponseEntity<Map<String, Object>> lexiconList(@RequestParam(value = "state", defaultValue = "pending") String state,
                                                          @RequestParam(value = "lang", required = false) String lang,
                                                          @RequestParam(value = "cursor", required = false) String cursor,
                                                          @RequestParam(value = "limit", defaultValue = "50") int limit) {
        UUID me = SecurityUtils.requireCurrentUserId();
        int n = Math.max(1, Math.min(200, limit));
        long after = 0;
        try {
            if (cursor != null && !cursor.isBlank()) after = Long.parseLong(cursor);
        } catch (NumberFormatException ignored) {
            after = 0;
        }
        List<Map<String, Object>> items = new ArrayList<>();
        boolean more;
        long last = after;
        if (state.equals("pending")) {
            List<LexiconStore.Proposal> rows = lexiconStore.proposals("pending", lang, after, n + 1);
            more = rows.size() > n;
            for (LexiconStore.Proposal p : more ? rows.subList(0, n) : rows) {
                last = p.id();
                Map<String, Object> m = entryMap("p" + p.id(), p.term(), p.lang(), p.category(), p.severity(), p.match(), "pending", p.addedBy(), null, p.createdAt(), me);
                if (p.replacesId() != null) m.put("replacesId", "l" + p.replacesId());
                items.add(m);
            }
        } else if (state.equals("active") || state.equals("disabled")) {
            List<LexiconStore.Entry> rows = lexiconStore.entries(state.equals("active"), lang, after, n + 1);
            more = rows.size() > n;
            for (LexiconStore.Entry e : more ? rows.subList(0, n) : rows) {
                last = e.id();
                items.add(entryMap("l" + e.id(), e.term(), e.lang(), e.category(), e.severity(), e.match(), state, e.addedBy(), e.approvedBy(), e.addedAt(), me));
            }
        } else {
            return fail(HttpStatus.BAD_REQUEST, "INVALID_STATE", "Unknown state");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("nextCursor", more ? String.valueOf(last) : null);
        return ok(out);
    }

    private static Map<String, Object> entryMap(String id, String term, String lang, String category, int severity, String match, String state, UUID author,
                                                UUID approver, Instant at, UUID me) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("term", term);
        m.put("lang", lang);
        m.put("category", category);
        m.put("severity", severity);
        m.put("match", match);
        m.put("state", state);
        m.put("authorId", author == null ? null : author.toString());
        m.put("authoredByMe", author != null && author.equals(me));
        m.put("approverId", approver == null ? null : approver.toString());
        m.put("createdAt", at == null ? null : at.toString());
        return m;
    }

    public record EntryBody(String term, String lang, String category, Integer severity, String match, String replacesId) {
    }

    @PostMapping("/lexicon")
    @PreAuthorize("hasRole('ADMIN') and @textModRoles.lead(authentication)")
    public ResponseEntity<Map<String, Object>> lexiconAdd(@RequestBody EntryBody body) {
        UUID me = SecurityUtils.requireCurrentUserId();
        try {
            Long replaces = body.replacesId() == null || body.replacesId().isBlank() ? null : parseEntryId(body.replacesId());
            long id = lexicon.propose(toEntry(body, false), replaces, me);
            audit(AuditOperation.CREATE, null, "TEXT_MOD_LEXICON_PROPOSE", "proposal=" + id + ", category=" + body.category() + ", lang=" + body.lang() + ", match=" + body.match());
            return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(Map.of("id", "p" + id));
        } catch (LexiconService.Refused r) {
            return lexiconFail(r);
        }
    }

    public record ImportBody(List<EntryBody> entries) {
    }

    /** JSON entries parsed from the CSV on the admin's computer: at most 20,000, every skeleton at most 80 characters, all or none. */
    @PostMapping("/lexicon/import")
    @PreAuthorize("hasRole('ADMIN') and @textModRoles.lead(authentication)")
    public ResponseEntity<Map<String, Object>> lexiconImport(@RequestBody ImportBody body) {
        UUID me = SecurityUtils.requireCurrentUserId();
        try {
            List<LexiconService.NewEntry> rows = new ArrayList<>();
            if (body != null && body.entries() != null) for (EntryBody e : body.entries()) rows.add(toEntry(e, false));
            int created = lexicon.importEntries(rows, me);
            audit(AuditOperation.CREATE, null, "TEXT_MOD_LEXICON_IMPORT", "entries=" + created);
            return ok(Map.of("created", created));
        } catch (LexiconService.Refused r) {
            return lexiconFail(r);
        }
    }

    public record TestBody(List<EntryBody> candidates, List<String> allowed) {
    }

    /** Checks candidates against the "must stay allowed" lines the reviewer pasted this session; the lines are read and thrown away. */
    @PostMapping("/lexicon/test")
    @PreAuthorize("hasRole('ADMIN') and @textModRoles.lead(authentication)")
    public ResponseEntity<Map<String, Object>> lexiconTest(@RequestBody TestBody body) {
        try {
            List<LexiconService.NewEntry> cand = new ArrayList<>();
            if (body != null && body.candidates() != null) for (EntryBody e : body.candidates()) cand.add(toEntry(e, true));
            LexiconService.TestResult r = lexicon.test(cand, body == null ? null : body.allowed());
            List<Map<String, Object>> cols = new ArrayList<>();
            for (LexiconService.Collision c : r.collisions()) cols.add(Map.of("candidate", c.candidate(), "line", c.line()));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", r.ok());
            out.put("collisions", cols);
            if (r.conflict() != null) out.put("conflict", r.conflict());
            return ok(out);
        } catch (LexiconService.Refused r) {
            return lexiconFail(r);
        }
    }

    @PostMapping("/lexicon/{id}/approve")
    @PreAuthorize("hasRole('ADMIN') and @textModRoles.lead(authentication)")
    public ResponseEntity<Map<String, Object>> lexiconApprove(@PathVariable("id") String id) {
        UUID me = SecurityUtils.requireCurrentUserId();
        try {
            if (!id.startsWith("p")) return fail(HttpStatus.BAD_REQUEST, "NOT_PENDING", "Only a pending entry can be approved.");
            lexicon.approve(parseId(id.substring(1)), me);
            audit(AuditOperation.UPDATE, null, "TEXT_MOD_LEXICON_APPROVE", "proposal=" + id.substring(1));
            return ok(Map.of("ok", true));
        } catch (LexiconService.Refused r) {
            return lexiconFail(r);
        }
    }

    @PostMapping("/lexicon/{id}/disable")
    @PreAuthorize("hasRole('ADMIN') and @textModRoles.lead(authentication)")
    public ResponseEntity<Map<String, Object>> lexiconDisable(@PathVariable("id") String id) {
        UUID me = SecurityUtils.requireCurrentUserId();
        try {
            boolean proposal = id.startsWith("p");
            lexicon.disable(parseId(proposal || id.startsWith("l") ? id.substring(1) : id), proposal, me);
            audit(AuditOperation.UPDATE, null, "TEXT_MOD_LEXICON_DISABLE", (proposal ? "proposal=" : "entry=") + id.replaceAll("^[pl]", ""));
            return ok(Map.of("ok", true));
        } catch (LexiconService.Refused r) {
            return lexiconFail(r);
        }
    }

    private ResponseEntity<Map<String, Object>> lexiconFail(LexiconService.Refused r) {
        return switch (r.code()) {
            case "same_person" -> fail(HttpStatus.FORBIDDEN, "LEXICON_SAME_PERSON", "The author may not approve their own entry.");
            case "not_found" -> fail(HttpStatus.NOT_FOUND, "NOT_FOUND", "Not found");
            case "not_pending" -> fail(HttpStatus.CONFLICT, "NOT_PENDING", "This entry was already answered.");
            default -> fail(HttpStatus.BAD_REQUEST, r.code(), "The word list refused this: " + r.code());
        };
    }

    private static LexiconService.NewEntry toEntry(EntryBody e, boolean lenient) {
        if (e == null) throw new LexiconService.Refused("entry");
        String lang = e.lang() == null && lenient ? "any" : e.lang();
        String cat = e.category() == null && lenient ? "profanity" : e.category();
        int sev = e.severity() == null ? (lenient ? 1 : 0) : e.severity();
        String match = e.match() == null && lenient ? "word" : e.match();
        return new LexiconService.NewEntry(e.term(), lang, cat, sev, match);
    }

    // ───────────── settings and stop-everything (leads) ─────────────

    @GetMapping("/config")
    @PreAuthorize("hasRole('ADMIN') and @textModRoles.lead(authentication)")
    public ResponseEntity<Map<String, Object>> configGet() {
        ConfigStore.Snapshot s = configStore.load();
        TextConfigService.View v = config.view();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("configVersion", s.version());
        out.put("updatedAt", s.updatedAt() == null ? null : s.updatedAt().toString());
        out.put("updatedBy", s.updatedBy() == null ? null : s.updatedBy().toString());
        Map<String, Object> surfaces = new LinkedHashMap<>();
        for (String name : TextMod.SURFACES) {
            ConfigStore.Surface x = s.surfaces().get(name);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("mode", x.mode());
            m.put("rolloutPercent", x.rolloutPercent());
            surfaces.put(name, m);
        }
        out.put("surfaces", surfaces);
        out.put("thresholds", mapper.convertValue(config.thresholdsJson(v.textConfig().thresholds()), Map.class));     // plain maps: the same under any JSON converter
        out.put("strikeDays", s.strikeDays());
        out.put("guardEnabled", s.guardEnabled());
        out.put("guardAllUncovered", s.guardAllUncovered());
        out.put("guardFrom", s.guardFrom());
        List<Map<String, Object>> history = new ArrayList<>();
        for (ConfigStore.AuditRow a : configStore.history(20)) history.add(historyRow(a));
        out.put("history", history);
        return ok(out);
    }

    private Map<String, Object> historyRow(ConfigStore.AuditRow a) {
        Map<String, Object> m = new LinkedHashMap<>();
        long version = 0;
        StringBuilder summary = new StringBuilder();
        try {
            JsonNode n = mapper.readTree(a.afterJson());
            version = n.path("version").asLong(0);
            n.path("surfaces").fields().forEachRemaining(e -> {
                String mode = e.getValue().path("mode").asText();
                if (!mode.equals("off")) summary.append(summary.length() == 0 ? "" : ", ").append(e.getKey()).append(' ').append(mode).append(' ').append(e.getValue().path("rolloutPercent").asInt()).append('%');
            });
        } catch (Exception ignored) {
            // an unreadable audit row still shows when and by whom
        }
        m.put("version", version);
        m.put("at", a.at() == null ? null : a.at().toString());
        m.put("by", a.by() == null ? null : a.by().toString());
        m.put("summary", summary.length() == 0 ? "Everything off" : summary.toString());
        return m;
    }

    @PutMapping("/config")
    @PreAuthorize("hasRole('ADMIN') and @textModRoles.lead(authentication)")
    public ResponseEntity<Map<String, Object>> configPut(@RequestBody(required = false) Map<String, Object> raw) {
        UUID me = SecurityUtils.requireCurrentUserId();
        // a plain map in, one tree out: the same whichever JSON library the converter uses
        JsonNode body = raw == null ? null : mapper.valueToTree(raw);
        if (body == null || !body.isObject() || !body.path("expectedVersion").isNumber()) return fail(HttpStatus.BAD_REQUEST, "INVALID_CONFIG", "expectedVersion is required.");
        boolean hasThresholds = body.hasNonNull("thresholds");
        if (hasThresholds && !body.path("calibrationReport").asBoolean(false)) {
            return fail(HttpStatus.BAD_REQUEST, "CALIBRATION_REPORT_REQUIRED", "A calibration report is needed to change the thresholds.");
        }
        Map<String, ConfigStore.Surface> surfaces = new LinkedHashMap<>();
        JsonNode su = body.path("surfaces");
        if (su.isObject()) {
            for (var it = su.fields(); it.hasNext(); ) {
                var e = it.next();
                JsonNode x = e.getValue();
                if (!x.path("mode").isTextual() || !x.path("rolloutPercent").canConvertToInt()) return fail(HttpStatus.BAD_REQUEST, "mode", "Bad mode or roll-out.");
                surfaces.put(e.getKey(), new ConfigStore.Surface(x.path("mode").asText(), x.path("rolloutPercent").asInt()));
            }
        }
        try {
            TextConfigService.View v = config.change(new TextConfigService.Change(body.path("expectedVersion").asLong(), surfaces, body.path("strikeDays").asInt(0),
                    body.hasNonNull("guardAllUncovered") ? body.path("guardAllUncovered").asBoolean() : config.view().snapshot().guardAllUncovered(), body.path("guardFrom").asDouble(Double.NaN),
                    body.hasNonNull("guardEnabled") ? body.path("guardEnabled").asBoolean() : null, hasThresholds ? body.get("thresholds") : null), me);
            audit(AuditOperation.UPDATE, null, "TEXT_MOD_CONFIG_UPDATE", "version=" + v.snapshot().version() + (hasThresholds ? ", thresholds=yes" : ""));
            return ok(Map.of("configVersion", v.snapshot().version()));
        } catch (TextConfigService.Stale e) {
            return fail(HttpStatus.CONFLICT, "CONFIG_STALE", "The settings changed since you opened them.");
        } catch (TextConfigService.Refused e) {
            return fail(HttpStatus.BAD_REQUEST, e.code(), "The settings were refused: " + e.code());
        }
    }

    /** Every surface to {@code lexicon_only}: effective on every server within 60 seconds (the settings are cached for 30). Works with the model down. */
    @PostMapping("/stop-everything")
    @PreAuthorize("hasRole('ADMIN') and @textModRoles.lead(authentication)")
    public ResponseEntity<Map<String, Object>> stopEverything(@RequestBody(required = false) Map<String, Object> body) {
        UUID me = SecurityUtils.requireCurrentUserId();
        Object r = body == null ? null : body.get("reason");
        String reason = r == null ? "" : String.valueOf(r);
        TextConfigService.View v;
        try {
            v = config.stopEverything(me);
        } catch (TextConfigService.Stale e) {
            return fail(HttpStatus.CONFLICT, "CONFIG_STALE", "The settings changed while you pressed the button. Press it again.");
        }
        audit(AuditOperation.UPDATE, null, "TEXT_MOD_STOP_EVERYTHING", "version=" + v.snapshot().version() + (reason.isBlank() ? "" : ", reason=" + (reason.length() > 200 ? reason.substring(0, 200) : reason)));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("effectiveWithinSeconds", 60);
        out.put("configVersion", v.snapshot().version());
        return ok(out);
    }

    // ───────────── helpers ─────────────

    private static long parseId(String id) {
        try {
            return Long.parseLong(id);
        } catch (NumberFormatException e) {
            throw TextReviewService.notFound();
        }
    }

    private static long parseEntryId(String id) {
        String n = id.startsWith("l") ? id.substring(1) : id;
        try {
            return Long.parseLong(n);
        } catch (NumberFormatException e) {
            throw new LexiconService.Refused("replaces");
        }
    }
}
