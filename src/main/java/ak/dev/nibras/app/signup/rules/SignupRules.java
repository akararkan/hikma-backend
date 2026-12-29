package ak.dev.nibras.app.signup.rules;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.DoubleSupplier;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sign-up rules: names, username, birthday, password, interests, sign-up steps and OTP sending limits.
 *
 * <p>Exact port of {@code docs/signup/code/signup.ts}. Pure functions: no database, no network, no clock (the caller
 * passes "now" and "today"). The contract with the TypeScript original is {@code src/test/resources/signup/golden.json}.
 * Nothing here logs: phone numbers, codes, birth dates and passwords must never reach a log.
 *
 * <p>JavaScript details that matter and how they are matched: {@code Array.from(s).length} counts code points
 * ({@code codePointCount}); {@code String.length} counts UTF-16 units (the same in Java); {@code \s} and {@code trim()}
 * use the JavaScript white-space set (see {@link #WS}); {@code Math.imul} is plain Java {@code int} multiplication.
 */
public final class SignupRules {

    private SignupRules() {
    }

    // ───────────────────────── result type ─────────────────────────

    /** Either a value or a refusal {@code code}. */
    public sealed interface Result<T> permits Ok, Fail {
        boolean ok();

        /** The value; only valid when {@link #ok()}. */
        T value();

        /** The refusal code; only valid when not {@link #ok()}. */
        String code();
    }

    public record Ok<T>(T value) implements Result<T> {
        @Override
        public boolean ok() {
            return true;
        }

        @Override
        public String code() {
            throw new IllegalStateException("ok result has no code");
        }
    }

    public record Fail<T>(String code) implements Result<T> {
        @Override
        public boolean ok() {
            return false;
        }

        @Override
        public T value() {
            throw new IllegalStateException("failed result has no value: " + code);
        }
    }

    static <T> Result<T> ok(T value) {
        return new Ok<>(value);
    }

    static <T> Result<T> fail(String code) {
        return new Fail<>(code);
    }

    // ───────────────────────── JavaScript helpers ─────────────────────────

    /** JavaScript {@code \s} and {@code String.prototype.trim} set. */
    private static final String WS = "\\t\\n\\u000B\\f\\r \\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF";
    private static final Pattern WS_RUN = Pattern.compile("[" + WS + "]+");

    private static boolean isJsSpace(int c) {
        return c == '\t' || c == '\n' || c == 0x0B || c == '\f' || c == '\r' || c == ' ' || c == 0xA0 || c == 0x1680
                || (c >= 0x2000 && c <= 0x200A) || c == 0x2028 || c == 0x2029 || c == 0x202F || c == 0x205F || c == 0x3000 || c == 0xFEFF;
    }

    /** {@code String.prototype.trim()} of JavaScript. */
    static String jsTrim(String s) {
        int a = 0, b = s.length();
        while (a < b && isJsSpace(s.charAt(a))) a++;
        while (b > a && isJsSpace(s.charAt(b - 1))) b--;
        return s.substring(a, b);
    }

    private static int cpCount(String s) {
        return s.codePointCount(0, s.length());
    }

    private static List<String> codePoints(String s) {
        List<String> out = new ArrayList<>();
        s.codePoints().forEach(cp -> out.add(new String(Character.toChars(cp))));
        return out;
    }

    private static String nfc(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFC);
    }

    private static String nfkc(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFKC);
    }

    private static String nfd(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFD);
    }

    // ───────────────────────── names ─────────────────────────

    public static final class NAME {
        public static final int MAX_CHARS = 40;
        public static final int MAX_PUNCT = 2;
        public static final int MAX_RUN = 3;

        private NAME() {
        }
    }

    private static final Pattern CONTROL = Pattern.compile("[\\p{Cc}\\p{Zl}\\p{Zp}]");
    // soft hyphen, tatweel, zero-width space, zero-width joiner, LRM/RLM, bidi overrides and isolates, word joiner and
    // invisible operators, BOM. NOT removed: U+200C (zero-width non-joiner); Kurdish, Persian and Arabic spelling needs it.
    private static final Pattern INVISIBLE = Pattern.compile("[\\u00AD\\u0640\\u200B\\u200D\\u200E\\u200F\\u202A-\\u202E\\u2060-\\u2064\\u2066-\\u2069\\uFEFF]");
    private static final Pattern ZWNJ_EDGES = Pattern.compile("^\\u200C+|\\u200C+$");
    private static final Pattern ZWNJ_RUN = Pattern.compile("\\u200C{2,}");

    /** NFC, control and invisible characters removed, spaces collapsed, ZWNJ trimmed at word edges. */
    public static String normalizeName(String raw) {
        String s = INVISIBLE.matcher(CONTROL.matcher(nfc(raw)).replaceAll(" ")).replaceAll("");
        StringBuilder out = new StringBuilder();
        for (String w : WS_RUN.split(s, -1)) {
            String t = ZWNJ_RUN.matcher(ZWNJ_EDGES.matcher(w).replaceAll("")).replaceAll("\u200C");
            if (t.isEmpty()) continue;
            if (out.length() > 0) out.append(' ');
            out.append(t);
        }
        return out.toString();
    }

    /** Names of the scripts the check tells apart; everything else is "Other" (as in the TypeScript list). */
    private static final Set<Character.UnicodeScript> KNOWN_SCRIPTS = Set.of(
            Character.UnicodeScript.LATIN, Character.UnicodeScript.ARABIC, Character.UnicodeScript.CYRILLIC, Character.UnicodeScript.GREEK,
            Character.UnicodeScript.HEBREW, Character.UnicodeScript.ARMENIAN, Character.UnicodeScript.GEORGIAN, Character.UnicodeScript.DEVANAGARI,
            Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HANGUL,
            Character.UnicodeScript.THAI);

    /** Script of a letter: the Unicode Script property, like JavaScript {@code \p{Script=…}} (not Script_Extensions). */
    static String scriptOf(int cp) {
        Character.UnicodeScript s = Character.UnicodeScript.of(cp);
        return KNOWN_SCRIPTS.contains(s) ? s.name() : "Other";
    }

    private static final Pattern NAME_CHARS = Pattern.compile("^[\\p{L}\\p{M}\\u200C '\u2019-]+$");
    private static final Pattern PUNCT = Pattern.compile("['\u2019-]");
    private static final Pattern PUNCT_EDGE = Pattern.compile("(^|[" + WS + "])['\u2019-]|['\u2019-]([" + WS + "]|$)");
    private static final Pattern REPEATED = Pattern.compile("(.)\\1{" + NAME.MAX_RUN + ",}");
    private static final Pattern HAS_LETTER = Pattern.compile("\\p{L}");

    /** Options for the name checks. A blocked word must already be in {@link #nameSearchKey} form. */
    public record NameOptions(Set<String> blockedWords, boolean requireLast) {
        public static final NameOptions NONE = new NameOptions(null, false);

        public NameOptions withRequireLast(boolean v) {
            return new NameOptions(blockedWords, v);
        }
    }

    /** One name part (first or last). {@code code} explains a refusal. */
    public static Result<String> validateNamePart(String raw, NameOptions opts) {
        String value = normalizeName(raw);
        if (value.isEmpty()) return fail("empty");
        if (cpCount(value) > NAME.MAX_CHARS) return fail("too_long");
        if (!NAME_CHARS.matcher(value).matches()) return fail("bad_char");
        if (!HAS_LETTER.matcher(value).find()) return fail("no_letter");
        int punct = 0;
        Matcher pm = PUNCT.matcher(value);
        while (pm.find()) punct++;
        if (punct > NAME.MAX_PUNCT || PUNCT_EDGE.matcher(value).find()) return fail("bad_punctuation");
        if (REPEATED.matcher(value).find()) return fail("repeated");
        for (String word : value.split(" ", -1)) {      // one script per word stops look-alike letters (a Cyrillic "a" inside Latin text)
            Set<String> scripts = new HashSet<>();
            word.codePoints().filter(Character::isLetter).forEach(cp -> scripts.add(scriptOf(cp)));
            if (scripts.size() > 1) return fail("mixed_script");
        }
        if (opts != null && opts.blockedWords() != null) {
            for (String w : value.split(" ", -1)) {
                if (opts.blockedWords().contains(nameSearchKey(w))) return fail("blocked_word");
            }
        }
        return ok(value);
    }

    public static Result<String> validateNamePart(String raw) {
        return validateNamePart(raw, NameOptions.NONE);
    }

    /** A validated name. {@code last} is null when the person gave one name. */
    public record Names(String first, String last, String full) {
    }

    /** First name is required. Last name is optional unless {@code requireLast}. Codes look like "first:too_long". */
    public static Result<Names> validateNames(String first, String last, NameOptions opts) {
        NameOptions o = opts == null ? NameOptions.NONE : opts;
        Result<String> f = validateNamePart(first, o);
        if (!f.ok()) return fail("first:" + f.code());
        boolean hasLast = last != null && !normalizeName(last).isEmpty();
        if (!hasLast) return o.requireLast() ? fail("last:empty") : ok(new Names(f.value(), null, f.value()));
        Result<String> l = validateNamePart(last, o);
        if (!l.ok()) return fail("last:" + l.code());
        return ok(new Names(f.value(), l.value(), f.value() + " " + l.value()));
    }

    public static Result<Names> validateNames(String first, String last) {
        return validateNames(first, last, NameOptions.NONE);
    }

    // Letters people mix up when typing on an Arabic keyboard. Everything folds to the Arabic-keyboard letter.
    private static final Map<String, String> KEY_MAP = map(
            "ی", "ي", "ى", "ي", "ێ", "ي", "ئ", "", "ء", "", "ک", "ك", "گ", "ك", "ڭ", "ك", "پ", "ب", "چ", "ج", "ژ", "ز", "ڤ", "ف", "ڕ", "ر", "ڵ", "ل", "ۆ", "و", "ؤ", "و",
            "ە", "ه", "ة", "ه", "ۀ", "ه", "ھ", "ه", "ہ", "ه", "ں", "ن", "أ", "ا", "إ", "ا", "آ", "ا", "ٱ", "ا",
            "ı", "i", "ł", "l", "ø", "o", "đ", "d", "ð", "d", "ß", "ss", "æ", "ae", "œ", "oe", "þ", "th");
    private static final Map<String, String> DIGITS = map(
            "٠", "0", "١", "1", "٢", "2", "٣", "3", "٤", "4", "٥", "5", "٦", "6", "٧", "7", "٨", "8", "٩", "9",
            "۰", "0", "۱", "1", "۲", "2", "۳", "3", "۴", "4", "۵", "5", "۶", "6", "۷", "7", "۸", "8", "۹", "9");

    private static Map<String, String> map(String... kv) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return Map.copyOf(m);
    }

    private static final Pattern TATWEEL = Pattern.compile("\u0640");
    private static final Pattern MARKS = Pattern.compile("\\p{M}");
    private static final Pattern ZWNJ_ZWJ = Pattern.compile("[\u200C\u200D]");
    private static final Pattern NOT_ALNUM = Pattern.compile("[^\\p{L}\\p{N} ]");

    /** A search key for finding people by name: same key for ك/ک, ي/ی, ە/ه, accents, case, digits in any script. NOT for display. */
    public static String nameSearchKey(String raw) {
        String s = TATWEEL.matcher(nfkc(raw).toLowerCase(Locale.ROOT)).replaceAll("");
        StringBuilder out = new StringBuilder();
        for (String ch : codePoints(s)) {
            String m = KEY_MAP.get(ch);
            if (m == null) m = DIGITS.get(ch);
            out.append(m != null ? m : ch);
        }
        s = ZWNJ_ZWJ.matcher(MARKS.matcher(nfd(out.toString())).replaceAll("")).replaceAll("");
        s = NOT_ALNUM.matcher(s).replaceAll(" ");
        return jsTrim(WS_RUN.matcher(s).replaceAll(" "));
    }

    // ───────────────────────── username ─────────────────────────

    public static final class USERNAME {
        public static final int MIN = 3;
        public static final int MAX = 30;
        public static final int MAX_DIGITS = 6;

        private USERNAME() {
        }
    }

    public static String normalizeUsername(String raw) {
        String s = jsTrim(nfkc(raw));
        if (s.startsWith("@")) s = s.substring(1);
        return s.toLowerCase(Locale.ROOT);
    }

    // Words nobody may take. The brand name is NOT blocked as a prefix: "Nibras" is also an ordinary given name,
    // so only the exact brand handles are reserved. Must equal RESERVED_USERNAMES in signup.ts and the SQL table
    // reserved_usernames (SignupReservedParityTest and golden.json 'reservedSkeletons' prove it).
    public static final List<String> RESERVED_USERNAMES = List.of(
            "admin", "administrator", "root", "support", "help", "helpdesk", "security", "official", "verified", "staff", "team", "moderator", "mod", "system",
            "null", "undefined", "api", "www", "mail", "info", "contact", "abuse", "press", "legal", "privacy", "terms", "login", "logout", "signup", "register",
            "settings", "explore", "search", "reels", "stories", "story", "chat", "messages", "notifications", "activity", "anonymous", "everyone", "here", "me", "you",
            "user", "users", "profile", "home", "feed", "tags", "tag", "hashtag", "hashtags", "create", "new", "edit", "delete", "post", "posts",
            "nibras", "nibrasapp", "nibrasofficial", "nibrassupport", "nibrasteam", "nibrashelp", "nibrassecurity",
            // the real web routes and static paths (Phase 0, 2026-12-29: App.jsx, backend link landings, public/)
            "policies", "p", "r", "u", "q", "t", "join", "dev", "unavailable", "people", "qr", "uploads", "assets", "favicon", "ika", "qna", "research",
            "saved", "download", "app", "share", "about", "verify", "auth", "health", "actuator", "onboarding", "signin", "guidelines", "follow-requests");

    private static final Pattern DOT_UNDERSCORE = Pattern.compile("[._]");
    private static final String LOOK_FROM = "01345789i";
    private static final String LOOK_TO = "oleastbgl";

    /** Look-alike folding: a.d.m.i.n, adm1n, admln, rn/m all reduce to the same skeleton. */
    public static String usernameSkeleton(String key) {
        String s = DOT_UNDERSCORE.matcher(key).replaceAll("");
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int k = LOOK_FROM.indexOf(c);
            b.append(k >= 0 ? LOOK_TO.charAt(k) : c);
        }
        return b.toString().replace("rn", "m").replace("vv", "w");
    }

    private static final Set<String> RESERVED_SKELETONS = skeletons(RESERVED_USERNAMES);

    private static Set<String> skeletons(Collection<String> words) {
        Set<String> s = new HashSet<>();
        for (String w : words) s.add(usernameSkeleton(w));
        return Set.copyOf(s);
    }

    /** The reserved skeletons, sorted (the shape golden.json 'reservedSkeletons' uses). */
    public static List<String> reservedSkeletons() {
        return new ArrayList<>(new TreeSet<>(RESERVED_SKELETONS));
    }

    public static boolean isReservedUsername(String key) {
        return RESERVED_SKELETONS.contains(usernameSkeleton(key));
    }

    private static final Pattern USERNAME_CHARS = Pattern.compile("^[a-z0-9._]+$");
    private static final Pattern USERNAME_EDGE = Pattern.compile("^[._]|[._]$");
    private static final Pattern ALL_DIGITS = Pattern.compile("^[0-9]+$");

    /** Latin letters, digits, dot and underscore only. Arabic-script usernames are not allowed (look-alike letters make them unsafe to compare). */
    public static Result<String> validateUsername(String raw, Predicate<String> reserved) {
        String key = normalizeUsername(raw);
        int n = cpCount(key);
        if (n < USERNAME.MIN) return fail("too_short");
        if (n > USERNAME.MAX) return fail("too_long");
        if (!USERNAME_CHARS.matcher(key).matches()) return fail("bad_char");
        if (USERNAME_EDGE.matcher(key).find()) return fail("bad_edge");
        if (key.contains("..")) return fail("double_dot");
        if (ALL_DIGITS.matcher(DOT_UNDERSCORE.matcher(key).replaceAll("")).matches()) return fail("all_digits");
        long digits = key.chars().filter(c -> c >= '0' && c <= '9').count();
        if (digits > USERNAME.MAX_DIGITS) return fail("too_many_digits");   // 7 or more digits looks like a phone number
        if (reserved.test(key)) return fail("reserved");
        return ok(key);
    }

    public static Result<String> validateUsername(String raw) {
        return validateUsername(raw, SignupRules::isReservedUsername);
    }

    // Sorani/Arabic letters → Latin, best effort. Short vowels are not written, so the result is only a starting point.
    private static final Map<String, String> TRANSLIT = map(
            "ئ", "", "ء", "", "ا", "a", "آ", "a", "أ", "a", "إ", "a", "ب", "b", "پ", "p", "ت", "t", "ث", "s", "ج", "j", "چ", "ch", "ح", "h", "خ", "kh", "د", "d", "ذ", "z",
            "ر", "r", "ڕ", "r", "ز", "z", "ژ", "zh", "س", "s", "ش", "sh", "ص", "s", "ض", "d", "ط", "t", "ظ", "z", "ع", "a", "غ", "gh", "ف", "f", "ڤ", "v", "ق", "q",
            "ک", "k", "ك", "k", "گ", "g", "ل", "l", "ڵ", "l", "م", "m", "ن", "n", "ه", "h", "ە", "e", "ة", "a", "و", "w", "ۆ", "o", "ۊ", "u", "ؤ", "w",
            "ی", "i", "ي", "i", "ى", "a", "ێ", "e");
    private static final Pattern NOT_A_Z09 = Pattern.compile("[^a-z0-9]");
    private static final Pattern LOWER_AZ = Pattern.compile("^[a-z]+$");

    /** Words of a name as lowercase a-z0-9 pieces. Latin accents are stripped. Arabic script goes through TRANSLIT. Other scripts are dropped. */
    public static List<String> latinParts(String name) {
        List<String> parts = new ArrayList<>();
        for (String word : normalizeName(name).split(" ", -1)) {
            StringBuilder w = new StringBuilder();
            for (String ch : codePoints(word.toLowerCase(Locale.ROOT))) {
                String d = DIGITS.get(ch);
                String t = TRANSLIT.get(ch);
                String k = KEY_MAP.get(ch);
                if (d != null) w.append(d);
                else if (t != null) w.append(t);
                else if (k != null && !k.isEmpty() && LOWER_AZ.matcher(k).matches()) w.append(k);
                else w.append(NOT_A_Z09.matcher(nfd(ch)).replaceAll(""));
            }
            if (w.length() > 0) parts.add(w.toString());
        }
        return parts;
    }

    /** A tiny seeded random generator (mulberry32). Tests and golden.json use it so results repeat. */
    public static DoubleSupplier seededRandom(long seed) {
        final int[] a = {(int) seed};                 // seed >>> 0 keeps the low 32 bits
        return () -> {
            a[0] += 0x6D2B79F5;
            int t = a[0];
            t = (t ^ (t >>> 15)) * (t | 1);           // Math.imul
            t ^= t + (t ^ (t >>> 7)) * (t | 61);
            return ((t ^ (t >>> 14)) & 0xFFFFFFFFL) / 4294967296.0;
        };
    }

    /** Candidate usernames in priority order: plain forms first, then forms with 2 or 3 digits. All valid. The caller removes taken ones with ONE database query. */
    public static List<String> usernameCandidates(String first, String last, DoubleSupplier rng, int count) {
        String f = String.join("", latinParts(first));
        String l = last != null && !last.isEmpty() ? String.join("", latinParts(last)) : "";
        List<String> bases = new ArrayList<>();
        if (!f.isEmpty() && !l.isEmpty()) {
            bases.addAll(List.of(f + "." + l, f + l, f + "_" + l, f.charAt(0) + "." + l, l + "." + f, f));
        } else if (!f.isEmpty() || !l.isEmpty()) {
            bases.add(!f.isEmpty() ? f : l);
        }
        if (bases.isEmpty()) bases.add("user");
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String b : bases) addCandidate(b, seen, out);
        List<String> favourites = bases.subList(0, Math.min(3, bases.size()));
        for (int guard = 0; out.size() < count && guard < count * 25; guard++) {
            int digits = rng.getAsDouble() < 0.7 ? 2 : 3;
            int lo = digits == 2 ? 10 : 100;
            long n = lo + (long) Math.floor(rng.getAsDouble() * 9 * lo);
            String base = favourites.get((int) Math.floor(rng.getAsDouble() * favourites.size()));
            base = base.substring(0, Math.min(base.length(), USERNAME.MAX - digits)).replaceAll("[._]+$", "");
            addCandidate(base + n, seen, out);
        }
        if (out.isEmpty()) addCandidate("user" + (100000 + (long) Math.floor(rng.getAsDouble() * 900000)), seen, out);
        return out;
    }

    public static List<String> usernameCandidates(String first, String last, DoubleSupplier rng) {
        return usernameCandidates(first, last, rng, 30);
    }

    private static void addCandidate(String s, Set<String> seen, List<String> out) {
        String k = normalizeUsername(s);
        if (!seen.contains(k) && validateUsername(k).ok()) {
            seen.add(k);
            out.add(k);
        }
    }

    public static List<String> pickAvailable(List<String> candidates, Set<String> taken, int max) {
        List<String> out = new ArrayList<>();
        for (String c : candidates) {
            if (out.size() >= max) break;
            if (!taken.contains(c)) out.add(c);
        }
        return out;
    }

    public static List<String> pickAvailable(List<String> candidates, Set<String> taken) {
        return pickAvailable(candidates, taken, 6);
    }

    // ───────────────────────── birthday and age ─────────────────────────

    public record YMD(int y, int m, int d) {
    }

    private static final Pattern ISO_DATE = Pattern.compile("^([0-9]{4})-([0-9]{2})-([0-9]{2})$");

    public static YMD parseIsoDate(String s) {
        if (s == null) return null;
        Matcher m = ISO_DATE.matcher(s);
        if (!m.matches()) return null;
        int y = Integer.parseInt(m.group(1)), mo = Integer.parseInt(m.group(2)), d = Integer.parseInt(m.group(3));
        if (y < 1 || mo < 1 || mo > 12) return null;
        boolean leap = (y % 4 == 0 && y % 100 != 0) || y % 400 == 0;
        int[] dim = {31, leap ? 29 : 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31};
        if (d < 1 || d > dim[mo - 1]) return null;
        return new YMD(y, mo, d);
    }

    /** Whole years. A 29 February birthday counts from 1 March in other years (the cautious reading for an age gate). Null when a date is invalid. */
    public static Integer ageOn(String birth, String today) {
        YMD b = parseIsoDate(birth), t = parseIsoDate(today);
        if (b == null || t == null) return null;
        return t.y() - b.y() - (t.m() < b.m() || (t.m() == b.m() && t.d() < b.d()) ? 1 : 0);
    }

    public static final class AGE {
        public static final int MIN = 13;
        public static final int ADULT = 18;
        public static final int MAX = 120;

        private AGE() {
        }
    }

    public enum AgeGroup {
        MINOR, ADULT;

        public String wire() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public record AgeInfo(int age, AgeGroup ageGroup) {
    }

    /** @param min the lowest allowed age; null means {@link AGE#MIN} */
    public static Result<AgeInfo> checkBirthDate(String birth, String today, Integer min) {
        if (parseIsoDate(birth) == null) return fail("invalid_date");
        Integer age = ageOn(birth, today);
        if (age == null) return fail("invalid_date");
        if (age < 0) return fail("future");
        if (age < (min != null ? min : AGE.MIN)) return fail("too_young");
        if (age > AGE.MAX) return fail("too_old");
        return ok(new AgeInfo(age, age >= AGE.ADULT ? AgeGroup.ADULT : AgeGroup.MINOR));
    }

    public static Result<AgeInfo> checkBirthDate(String birth, String today) {
        return checkBirthDate(birth, today, null);
    }

    // ───────────────────────── password ─────────────────────────

    public static final class PASSWORD {
        public static final int MIN = 8;
        public static final int MAX = 128;

        private PASSWORD() {
        }
    }

    /** Normalise before hashing and before comparing (NFKC), so the same password typed on two keyboards matches. */
    public static String normalizePassword(String pw) {
        return nfkc(pw);
    }

    /** Everything is optional (null). {@code common} holds lowercase common passwords. */
    public record PasswordContext(String username, String phoneDigits, List<String> names, Set<String> common) {
        public static final PasswordContext NONE = new PasswordContext(null, null, null, null);
    }

    /** Length and "is it guessable" checks only. No forced symbols or digits. Long passwords and spaces are welcome. */
    public static Result<Boolean> validatePassword(String pw, PasswordContext ctx) {
        PasswordContext c = ctx == null ? PasswordContext.NONE : ctx;
        String p = normalizePassword(pw);
        int n = cpCount(p);
        if (n < PASSWORD.MIN) return fail("too_short");
        if (n > PASSWORD.MAX) return fail("too_long");
        String lower = p.toLowerCase(Locale.ROOT);
        if (c.common() != null && c.common().contains(lower)) return fail("common");
        if (p.codePoints().distinct().count() == 1) return fail("repeated");
        List<String> parts = new ArrayList<>();
        parts.add(c.username() == null ? "" : c.username());
        if (c.names() != null) parts.addAll(c.names());
        for (String x : parts) {
            String xl = x.toLowerCase(Locale.ROOT);
            if (xl.length() >= 4 && (lower.equals(xl) || lower.contains(xl))) return fail("contains_identity");
        }
        String digits = (c.phoneDigits() == null ? "" : c.phoneDigits()).replaceAll("[^0-9]", "");
        if (digits.length() >= 7 && lower.replaceAll("[^0-9]", "").contains(digits.substring(digits.length() - 7))) return fail("contains_identity");
        return ok(Boolean.TRUE);
    }

    public static Result<Boolean> validatePassword(String pw) {
        return validatePassword(pw, PasswordContext.NONE);
    }

    // ───────────────────────── interests ─────────────────────────

    public record InterestRules(int min, int max, int maxLess) {
    }

    public static final InterestRules INTEREST_RULES = new InterestRules(3, 10, 10);

    public record Interests(List<String> selected, List<String> lessOf) {
    }

    /** {@code selected}: topics the person wants to see. {@code lessOf}: topics to show less. Duplicates are dropped, order is kept. */
    public static Result<Interests> validateInterests(List<String> selected, List<String> lessOf, Set<String> catalog, InterestRules rules) {
        List<String> s = new ArrayList<>(new LinkedHashSet<>(selected));
        List<String> l = new ArrayList<>(new LinkedHashSet<>(lessOf));
        for (String x : s) if (!catalog.contains(x)) return fail("unknown_topic");
        for (String x : l) if (!catalog.contains(x)) return fail("unknown_topic");
        for (String x : s) if (l.contains(x)) return fail("conflict");
        if (s.size() < rules.min()) return fail("too_few");
        if (s.size() > rules.max()) return fail("too_many");
        if (l.size() > rules.maxLess()) return fail("too_many_less");
        return ok(new Interests(List.copyOf(s), List.copyOf(l)));
    }

    public static Result<Interests> validateInterests(List<String> selected, List<String> lessOf, Set<String> catalog) {
        return validateInterests(selected, lessOf, catalog, INTEREST_RULES);
    }

    /** Parts are 0 or more and add up to 1. */
    public record FeedMix(double declared, double learned, double following, double popular, double explore) {
    }

    /**
     * Starting point for a NEW account's feed: what they picked, what they do, who they follow, what is popular, and some variety.
     * The numbers are tunable defaults, not measured results.
     */
    public static FeedMix coldStartMix(double signals, boolean hasInterests, long followCount) {
        double s = Double.isFinite(signals) ? Math.max(0, signals) : 0;
        double t = Math.min(s, 60) / 60;
        double declared = hasInterests ? 0.4 * (1 - t) : 0;
        double learned = 0.5 * t;
        double following = followCount > 0 ? 0.2 : 0;
        double popular = 0.3 * (1 - t) + 0.05 * t + (hasInterests ? 0 : 0.4 * (1 - t));
        double explore = 0.1;
        double sum = declared + learned + following + popular + explore;
        return new FeedMix(declared / sum, learned / sum, following / sum, popular / sum, explore / sum);
    }

    // ───────────────────────── signup steps ─────────────────────────

    public enum StepId {
        PHONE("phone"), OTP("otp"), NAME("name"), BIRTHDAY("birthday"), USERNAME("username"), SECURE("secure"),
        INTERESTS("interests"), AVATAR("avatar"), CONTACTS("contacts"), FOLLOW("follow"), NOTIFICATIONS("notifications");

        private final String wire;

        StepId(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }

        /** Null for an unknown step name. */
        public static StepId fromWire(String s) {
            for (StepId v : values()) if (v.wire.equals(s)) return v;
            return null;
        }
    }

    public enum Phase {
        IDENTITY, PERSONALIZE;

        public String wire() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public record StepDef(StepId id, Phase phase, boolean required) {
    }

    /** "identity" steps happen before the account exists. The account is created when "secure" is done. "personalize" steps come after and can be skipped. */
    public static final List<StepDef> STEPS = List.of(
            new StepDef(StepId.PHONE, Phase.IDENTITY, true),
            new StepDef(StepId.OTP, Phase.IDENTITY, true),
            new StepDef(StepId.NAME, Phase.IDENTITY, true),
            new StepDef(StepId.BIRTHDAY, Phase.IDENTITY, true),
            new StepDef(StepId.USERNAME, Phase.IDENTITY, true),
            new StepDef(StepId.SECURE, Phase.IDENTITY, true),
            new StepDef(StepId.INTERESTS, Phase.PERSONALIZE, false),
            new StepDef(StepId.AVATAR, Phase.PERSONALIZE, false),
            new StepDef(StepId.CONTACTS, Phase.PERSONALIZE, false),
            new StepDef(StepId.FOLLOW, Phase.PERSONALIZE, false),
            new StepDef(StepId.NOTIFICATIONS, Phase.PERSONALIZE, false));

    public enum Blocked {
        UNDERAGE, LOCKED;

        public String wire() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** Immutable. {@code blocked} is null when the flow is not blocked. */
    public record FlowState(List<StepId> done, List<StepId> skipped, Blocked blocked) {
        public FlowState {
            done = List.copyOf(done);
            skipped = List.copyOf(skipped);
        }
    }

    public static final FlowState START = new FlowState(List.of(), List.of(), null);

    public static final String FINISHED = "finished";
    public static final String BLOCKED = "blocked";

    private static int indexOf(StepId id) {
        for (int i = 0; i < STEPS.size(); i++) if (STEPS.get(i).id() == id) return i;
        return -1;
    }

    public static boolean accountExists(FlowState s) {
        return s.done().contains(StepId.SECURE);
    }

    /** The wire name of the next step, or {@link #FINISHED}, or {@link #BLOCKED}. */
    public static String nextStep(FlowState s) {
        if (s.blocked() != null) return BLOCKED;
        for (StepDef st : STEPS) if (!s.done().contains(st.id()) && !s.skipped().contains(st.id())) return st.id().wire();
        return FINISHED;
    }

    /** You may enter a step when every REQUIRED step before it is done. After the account exists you cannot go back into identity steps. */
    public static boolean canEnter(FlowState s, StepId step) {
        if (s.blocked() != null) return false;
        int i = step == null ? -1 : indexOf(step);
        if (i < 0) return false;
        if (STEPS.get(i).phase() == Phase.IDENTITY && accountExists(s)) return false;
        for (StepDef p : STEPS.subList(0, i)) if (p.required() && !s.done().contains(p.id())) return false;
        return true;
    }

    public static Result<FlowState> completeStep(FlowState s, StepId step) {
        if (!canEnter(s, step)) return fail("not_allowed");
        List<StepId> done = new ArrayList<>(s.done());
        if (!done.contains(step)) done.add(step);
        List<StepId> skipped = new ArrayList<>(s.skipped());
        skipped.removeIf(x -> x == step);
        return ok(new FlowState(done, skipped, s.blocked()));
    }

    public static Result<FlowState> skipStep(FlowState s, StepId step) {
        int i = step == null ? -1 : indexOf(step);
        if (i < 0) return fail("unknown_step");
        if (STEPS.get(i).required()) return fail("required");
        if (!canEnter(s, step)) return fail("not_allowed");
        List<StepId> skipped = new ArrayList<>(s.skipped());
        if (!skipped.contains(step)) skipped.add(step);
        return ok(new FlowState(s.done(), skipped, s.blocked()));
    }

    public static FlowState blockUnderage(FlowState s) {
        return new FlowState(s.done(), s.skipped(), Blocked.UNDERAGE);
    }

    public record Progress(int done, int total, int percent) {
    }

    public static Progress progress(FlowState s) {
        int done = 0;
        for (StepDef st : STEPS) if (s.done().contains(st.id()) || s.skipped().contains(st.id())) done++;
        return new Progress(done, STEPS.size(), (int) Math.round(100.0 * done / STEPS.size()));
    }

    // ───────────────────────── OTP sending limits ─────────────────────────
    // Attackers use sign-up forms to make you pay for SMS ("SMS pumping"). Limit per number, per IP, per device and per country.

    public static final class OTP {
        public static final int CODE_LENGTH = 6;
        public static final long TTL_MS = 5 * 60_000L;
        public static final int MAX_ATTEMPTS_PER_CODE = 5;
        public static final int PER_NUMBER_PER_HOUR = 3;
        public static final int PER_NUMBER_PER_DAY = 10;
        public static final int PER_IP_PER_HOUR = 10;
        public static final int PER_DEVICE_PER_DAY = 5;
        public static final List<Long> RESEND_DELAYS_MS = List.of(30_000L, 60_000L, 120_000L, 300_000L);
        public static final int LOCK_AFTER_FAILURES_PER_HOUR = 10;
        public static final long LOCK_MS = 30 * 60_000L;

        private OTP() {
        }
    }

    /** Nullable: {@code lastSendToNumberMs}, {@code lockedUntilMs}. */
    public record OtpContext(
            long nowMs, int sendsToNumberLastHour, int sendsToNumberLast24h, int sendsFromIpLastHour, int sendsFromDeviceLast24h,
            Long lastSendToNumberMs, int sendsToNumberInSession, int failedVerifiesLastHour, Long lockedUntilMs,
            boolean countryAllowed, long countryDailyBudgetLeft) {
    }

    public enum OtpWhy {
        COUNTRY("country"), LOCKED("locked"), TOO_SOON("too_soon"), NUMBER_HOUR("number_hour"), NUMBER_DAY("number_day"),
        IP("ip"), DEVICE("device"), COUNTRY_BUDGET("country_budget");

        private final String wire;

        OtpWhy(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    /** {@code why} and {@code retryAfterMs} are null when allowed (and {@code retryAfterMs} may be null when refused). */
    public record OtpDecision(boolean allow, OtpWhy why, Long retryAfterMs) {
        static OtpDecision allowed() {
            return new OtpDecision(true, null, null);
        }

        static OtpDecision refused(OtpWhy why, Long retryAfterMs) {
            return new OtpDecision(false, why, retryAfterMs);
        }
    }

    public static OtpDecision decideOtpSend(OtpContext c) {
        if (!c.countryAllowed()) return OtpDecision.refused(OtpWhy.COUNTRY, null);
        if (c.lockedUntilMs() != null && c.nowMs() < c.lockedUntilMs()) return OtpDecision.refused(OtpWhy.LOCKED, c.lockedUntilMs() - c.nowMs());
        if (c.failedVerifiesLastHour() >= OTP.LOCK_AFTER_FAILURES_PER_HOUR) return OtpDecision.refused(OtpWhy.LOCKED, OTP.LOCK_MS);
        if (c.lastSendToNumberMs() != null && c.sendsToNumberInSession() > 0) {
            long delay = OTP.RESEND_DELAYS_MS.get(Math.min(c.sendsToNumberInSession(), OTP.RESEND_DELAYS_MS.size()) - 1);
            long wait = delay - (c.nowMs() - c.lastSendToNumberMs());
            if (wait > 0) return OtpDecision.refused(OtpWhy.TOO_SOON, wait);
        }
        if (c.sendsToNumberLastHour() >= OTP.PER_NUMBER_PER_HOUR) return OtpDecision.refused(OtpWhy.NUMBER_HOUR, null);
        if (c.sendsToNumberLast24h() >= OTP.PER_NUMBER_PER_DAY) return OtpDecision.refused(OtpWhy.NUMBER_DAY, null);
        if (c.sendsFromIpLastHour() >= OTP.PER_IP_PER_HOUR) return OtpDecision.refused(OtpWhy.IP, null);
        if (c.sendsFromDeviceLast24h() >= OTP.PER_DEVICE_PER_DAY) return OtpDecision.refused(OtpWhy.DEVICE, null);
        if (c.countryDailyBudgetLeft() <= 0) return OtpDecision.refused(OtpWhy.COUNTRY_BUDGET, null);
        return OtpDecision.allowed();
    }

    /** For callers that build lists of step ids from text. */
    public static List<StepId> stepIds(String... wire) {
        return Arrays.stream(wire).map(StepId::fromWire).toList();
    }
}
