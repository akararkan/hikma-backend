package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.moderation.text.config.TextModProperties;
import ak.dev.nibras.app.moderation.text.rules.TextMod;
import ak.dev.nibras.app.moderation.text.store.ConfigStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The run-time settings of text moderation: the mode and roll-out of each surface, the thresholds, the guard settings and the strike period
 * (table {@code mod_text_config}, versioned, every change audited). Read through a 30-second in-process cache, so a change (and "stop everything")
 * is in force on every node within 30 seconds (the promise is 60). Default of every surface: {@code off}.
 */
@Slf4j
@Service
public class TextConfigService {

    public static final long CACHE_MS = 30_000;
    public static final List<String> MODES = List.of("off", "shadow", "lexicon_only", "enforce");

    /** A refused change; {@code code} is a short fixed word (the admin screen shows the explanation). */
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

    /** The stored version moved on since the screen was opened. */
    public static class Stale extends RuntimeException {
        public Stale() {
            super("stale");
        }
    }

    /** What the pipeline reads: the numbers and the version label of this config. */
    public record View(ConfigStore.Snapshot snapshot, TextMod.TextConfig textConfig, boolean guardEnabled, int strikeDays) {
        public String versionLabel() {
            return "c" + snapshot.version();
        }

        public ConfigStore.Surface surface(String s) {
            ConfigStore.Surface v = snapshot.surfaces().get(s);
            return v == null ? new ConfigStore.Surface("off", 0) : v;
        }
    }

    private final ConfigStore store;
    private final TextModProperties props;
    private final ObjectMapper mapper;
    private final Clock clock;
    private volatile View cached;
    private volatile long cachedAt;

    @Autowired
    public TextConfigService(ConfigStore store, TextModProperties props, ObjectMapper mapper) {
        this(store, props, mapper, Clock.systemUTC());
    }

    public TextConfigService(ConfigStore store, TextModProperties props, ObjectMapper mapper, Clock clock) {
        this.store = store;
        this.props = props;
        this.mapper = mapper;
        this.clock = clock;
    }

    /** The current settings. If the table cannot be read, the last good copy stays; with none, everything is off (the old pipeline runs). */
    public View view() {
        long now = clock.millis();
        View v = cached;
        if (v != null && now - cachedAt < CACHE_MS) return v;
        try {
            View fresh = build(store.load());
            cached = fresh;
            cachedAt = now;
            return fresh;
        } catch (Exception e) {
            log.warn("[MODTEXT] config could not be read ({}); keeping the last copy", e.getClass().getSimpleName());
            cachedAt = now - CACHE_MS + 5_000;               // look again in 5 seconds, not on every call
            return v != null ? v : build(offSnapshot());
        }
    }

    public void invalidate() {
        cached = null;
    }

    private static ConfigStore.Snapshot offSnapshot() {
        Map<String, ConfigStore.Surface> m = new LinkedHashMap<>();
        for (String s : TextMod.SURFACES) m.put(s, new ConfigStore.Surface("off", 0));
        return new ConfigStore.Snapshot(0, null, true, true, 0.5, 90, m, null, null);
    }

    private View build(ConfigStore.Snapshot snap) {
        TextMod.Thresholds t = TextMod.DEFAULT_THRESHOLDS;
        if (snap.thresholdsJson() != null) {
            try {
                TextMod.Result<TextMod.Thresholds> parsed = parseThresholds(mapper.readTree(snap.thresholdsJson()));
                if (parsed.ok()) t = parsed.value();
                else log.warn("[MODTEXT] stored thresholds refused ({}); the starting numbers are used", parsed.code());
            } catch (Exception e) {
                log.warn("[MODTEXT] stored thresholds unreadable; the starting numbers are used");
            }
        }
        return new View(snap, new TextMod.TextConfig(t, snap.guardAllUncovered(), snap.guardFrom()), snap.guardEnabled(), snap.strikeDays());
    }

    // ───────────── the effective mode of one person on one surface ─────────────

    /**
     * What this person gets on this surface: {@code off} (the old pipeline only, no row), {@code shadow} (decide and store, act none),
     * {@code lexicon_only} (only the word list acts) or {@code enforce}. A person outside the roll-out percent of an {@code enforce} surface gets
     * {@code shadow}; staff are always inside.
     */
    public String effectiveMode(String surface, UUID userId, boolean staff) {
        if (!props.isEnabled()) return "off";
        View v = view();
        ConfigStore.Surface s = v.surface(surface);
        String mode = s.mode();
        if (!mode.equals("enforce") && !mode.equals("lexicon_only")) return mode;
        // the roll-out holds for the emergency mode too: a surface that reached 10 percent of people is still only for those 10 percent after "stop everything"
        if (staff || inRollout(userId, s.rolloutPercent())) return mode;
        return "shadow";
    }

    /** A stable bucket 0..99 of the user id; the same person is always in the same bucket. */
    public static int bucket(UUID userId) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(("modtext-rollout|" + userId).getBytes(StandardCharsets.UTF_8));
            long n = ((h[0] & 0xffL) << 24) | ((h[1] & 0xffL) << 16) | ((h[2] & 0xffL) << 8) | (h[3] & 0xffL);
            return (int) (n % 100);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("sha-256 unavailable");
        }
    }

    public static boolean inRollout(UUID userId, int percent) {
        if (percent >= 100) return true;
        if (percent <= 0 || userId == null) return false;
        return bucket(userId) < percent;
    }

    // ───────────── thresholds JSON ─────────────

    /** {@code {profile:{coverage:{nudge,limit,hold,block}}}}, a band that is off is null or missing. */
    public static TextMod.Result<TextMod.Thresholds> parseThresholds(JsonNode node) {
        if (node == null || !node.isObject()) return new TextMod.Fail<>("missing");
        Map<String, Map<String, TextMod.Bands>> by = new LinkedHashMap<>();
        for (String p : TextMod.PROFILES) {
            JsonNode pn = node.get(p);
            if (pn == null || !pn.isObject()) return new TextMod.Fail<>("missing");
            Map<String, TextMod.Bands> cov = new LinkedHashMap<>();
            for (String c : TextMod.COVERAGES) {
                JsonNode cn = pn.get(c);
                if (cn == null || !cn.isObject()) return new TextMod.Fail<>("missing");
                Double[] v = new Double[4];
                String[] names = {"nudge", "limit", "hold", "block"};
                for (int i = 0; i < 4; i++) {
                    JsonNode x = cn.get(names[i]);
                    if (x == null || x.isNull()) continue;
                    if (!x.isNumber()) return new TextMod.Fail<>("bands");
                    v[i] = x.asDouble();
                    if (Double.isNaN(v[i])) return new TextMod.Fail<>("bands");
                }
                cov.put(c, new TextMod.Bands(v[0], v[1], v[2], v[3]));
            }
            by.put(p, cov);
        }
        return TextMod.validateThresholds(new TextMod.Thresholds(by));
    }

    public ObjectNode thresholdsJson(TextMod.Thresholds t) {
        ObjectNode out = mapper.createObjectNode();
        for (String p : TextMod.PROFILES) {
            ObjectNode pn = out.putObject(p);
            for (String c : TextMod.COVERAGES) {
                ObjectNode cn = pn.putObject(c);
                TextMod.Bands b = t.bands(p, c);
                put(cn, "nudge", b == null ? null : b.nudge());
                put(cn, "limit", b == null ? null : b.limit());
                put(cn, "hold", b == null ? null : b.hold());
                put(cn, "block", b == null ? null : b.block());
            }
        }
        return out;
    }

    private static void put(ObjectNode n, String k, Double v) {
        if (v == null) n.putNull(k);
        else n.put(k, v);
    }

    // ───────────── changing it (the admin screen) ─────────────

    /** The request of the admin screen. {@code thresholds} is null when the numbers are not changed. */
    public record Change(long expectedVersion, Map<String, ConfigStore.Surface> surfaces, int strikeDays, boolean guardAllUncovered, double guardFrom,
                         Boolean guardEnabled, JsonNode thresholds) {
    }

    /**
     * Checks and saves a change. Every rule is checked before anything is written; the old settings stay when anything is refused.
     *
     * @throws Refused when a value is wrong ({@code mode}, {@code rollout}, {@code strike_days}, {@code guard_from}, or the code of
     *                 {@code validateThresholds})
     * @throws Stale   when the stored version is not {@code expectedVersion}
     */
    public View change(Change c, UUID by) {
        ConfigStore.Snapshot cur = store.load();
        if (cur.version() != c.expectedVersion()) throw new Stale();
        Map<String, ConfigStore.Surface> next = new LinkedHashMap<>(cur.surfaces());
        if (c.surfaces() != null) {
            for (Map.Entry<String, ConfigStore.Surface> e : c.surfaces().entrySet()) {
                if (!TextMod.SURFACES.contains(e.getKey())) throw new Refused("surface");
                ConfigStore.Surface s = e.getValue();
                if (s == null || s.mode() == null || !MODES.contains(s.mode())) throw new Refused("mode");
                if (s.rolloutPercent() < 0 || s.rolloutPercent() > 100) throw new Refused("rollout");
                next.put(e.getKey(), s);
            }
        }
        if (c.strikeDays() < 1 || c.strikeDays() > 365) throw new Refused("strike_days");
        if (!(c.guardFrom() >= 0 && c.guardFrom() <= 1)) throw new Refused("guard_from");
        String thresholdsJson = cur.thresholdsJson();
        if (c.thresholds() != null && !c.thresholds().isNull()) {
            TextMod.Result<TextMod.Thresholds> parsed = parseThresholds(c.thresholds());
            if (!parsed.ok()) throw new Refused(parsed.code());
            thresholdsJson = thresholdsJson(parsed.value()).toString();
        }
        boolean guardEnabled = c.guardEnabled() == null ? cur.guardEnabled() : c.guardEnabled();
        ConfigStore.Snapshot n = new ConfigStore.Snapshot(cur.version() + 1, thresholdsJson, guardEnabled, c.guardAllUncovered(), c.guardFrom(), c.strikeDays(),
                next, null, by);
        return save(cur, n, by);
    }

    /**
     * The surfaces that are ON (enforce, or shadow) go to {@code lexicon_only} at once: the model stops, the word list keeps acting. A surface that is
     * OFF stays off (the emergency never switches a new surface on), the roll-out percents are kept (and {@link #effectiveMode} honours them for
     * {@code lexicon_only}), and a concurrent edit is retried once. Works with the model down.
     */
    public View stopEverything(UUID by) {
        for (int attempt = 0; ; attempt++) {
            ConfigStore.Snapshot cur = store.load();
            Map<String, ConfigStore.Surface> next = new LinkedHashMap<>(cur.surfaces());
            for (String s : TextMod.SURFACES) {
                ConfigStore.Surface was = cur.surfaces().get(s);
                if (was != null && (was.mode().equals("enforce") || was.mode().equals("shadow"))) next.put(s, new ConfigStore.Surface("lexicon_only", was.rolloutPercent()));
            }
            ConfigStore.Snapshot n = new ConfigStore.Snapshot(cur.version() + 1, cur.thresholdsJson(), cur.guardEnabled(), cur.guardAllUncovered(), cur.guardFrom(),
                    cur.strikeDays(), next, null, by);
            try {
                return save(cur, n, by);
            } catch (Stale e) {
                if (attempt >= 1) throw e;
                invalidate();
            }
        }
    }

    private View save(ConfigStore.Snapshot cur, ConfigStore.Snapshot n, UUID by) {
        String before = summaryJson(cur), after = summaryJson(n);
        long v = store.save(cur.version(), n, by, before, after, clock.instant());
        if (v < 0) throw new Stale();
        invalidate();
        return view();
    }

    /** The audit payload: modes, percents and numbers only (never text). */
    String summaryJson(ConfigStore.Snapshot s) {
        ObjectNode o = mapper.createObjectNode();
        o.put("version", s.version());
        ObjectNode su = o.putObject("surfaces");
        s.surfaces().forEach((k, v) -> su.putObject(k).put("mode", v.mode()).put("rolloutPercent", v.rolloutPercent()));
        o.put("strikeDays", s.strikeDays()).put("guardEnabled", s.guardEnabled()).put("guardAllUncovered", s.guardAllUncovered()).put("guardFrom", s.guardFrom());
        if (s.thresholdsJson() != null) {
            try {
                o.set("thresholds", mapper.readTree(s.thresholdsJson()));
            } catch (Exception ignored) {
                // unreadable numbers are simply not part of the summary
            }
        }
        return o.toString();
    }
}
