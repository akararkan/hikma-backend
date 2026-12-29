package ak.dev.nibras.app.signup.rules;

import ak.dev.nibras.app.signup.rules.SignupRules.AgeGroup;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Phone-contact discovery rules: what leaves the phone, how numbers are protected, who may be shown, and which
 * permission screen to use. Exact port of {@code docs/signup/code/contacts.ts}, without any phone-number library:
 * the number parser is passed in ({@link NumberParser}; {@link PhoneParser} is the built-in one).
 *
 * <p>Contact NAMES never leave the device: {@link DeviceContact} has no name field on purpose. Nothing here logs.
 */
public final class ContactRules {

    private ContactRules() {
    }

    // ───────────────────────── what is uploaded ─────────────────────────

    /** @param mobile true when the number can receive an SMS (a landline is never uploaded) */
    public record ParsedNumber(String e164, boolean mobile) {
    }

    /** Parses a raw number typed or stored on a phone. Returns null for junk. */
    @FunctionalInterface
    public interface NumberParser {
        ParsedNumber parse(String raw, String region);
    }

    /** An address-book entry reduced to its numbers. No name, no e-mail, no id. */
    public record DeviceContact(List<String> numbers) {
    }

    public static final class UPLOAD {
        public static final int MAX_CONTACTS = 5000;
        public static final int MAX_NUMBERS_PER_CONTACT = 3;
        public static final int BATCH_SIZE = 500;

        private UPLOAD() {
        }
    }

    /** {@code ownE164}, {@code maxContacts}, {@code maxNumbersPerContact} and {@code batchSize} may be null (defaults from {@link UPLOAD}). */
    public record PrepareOptions(String region, NumberParser parse, String ownE164, Integer maxContacts, Integer maxNumbersPerContact, Integer batchSize) {
        public static PrepareOptions of(String region, NumberParser parse) {
            return new PrepareOptions(region, parse, null, null, null, null);
        }

        public PrepareOptions withOwn(String own) {
            return new PrepareOptions(region, parse, own, maxContacts, maxNumbersPerContact, batchSize);
        }

        public PrepareOptions withLimits(Integer maxContacts, Integer maxNumbersPerContact, Integer batchSize) {
            return new PrepareOptions(region, parse, ownE164, maxContacts, maxNumbersPerContact, batchSize);
        }
    }

    public record UploadEntry(String e164, List<Integer> contactIndexes) {
    }

    public record PrepareStats(int contacts, int considered, int overCap, int numbersSeen, int numbersOverLimit, int invalid, int landline, int own, int duplicate, int unique) {
    }

    /**
     * @param numbers what is sent: unique E.164, sorted, nothing else
     * @param entries stays on the phone: entries[i] is numbers[i] and the contacts it came from
     */
    public record Prepared(List<String> numbers, List<UploadEntry> entries, List<List<String>> batches, PrepareStats stats) {
    }

    public static <T> List<List<T>> chunk(List<T> xs, int size) {
        int step = Math.max(1, size);
        List<List<T>> out = new ArrayList<>();
        for (int i = 0; i < xs.size(); i += step) out.add(List.copyOf(xs.subList(i, Math.min(xs.size(), i + step))));
        return out;
    }

    /** Turns the address book into the smallest possible upload: unique mobile numbers in E.164, sorted. Own number, landlines, junk and duplicates are dropped. */
    public static Prepared prepareUpload(List<DeviceContact> contacts, PrepareOptions o) {
        int cap = o.maxContacts() != null ? o.maxContacts() : UPLOAD.MAX_CONTACTS;
        int per = o.maxNumbersPerContact() != null ? o.maxNumbersPerContact() : UPLOAD.MAX_NUMBERS_PER_CONTACT;
        int considered = 0, seen = 0, overLimit = 0, invalid = 0, landline = 0, own = 0, duplicate = 0;
        Map<String, List<Integer>> byNumber = new LinkedHashMap<>();
        for (int ci = 0; ci < Math.min(contacts.size(), cap); ci++) {
            considered++;
            List<String> all = contacts.get(ci).numbers();
            overLimit += Math.max(0, all.size() - per);
            for (String raw : all.subList(0, Math.min(per, all.size()))) {
                seen++;
                ParsedNumber p = o.parse().parse(raw, o.region());
                if (p == null) {
                    invalid++;
                    continue;
                }
                if (!p.mobile()) {
                    landline++;
                    continue;
                }
                if (o.ownE164() != null && !o.ownE164().isEmpty() && p.e164().equals(o.ownE164())) {
                    own++;
                    continue;
                }
                List<Integer> list = byNumber.get(p.e164());
                if (list != null) {
                    duplicate++;
                    if (!list.contains(ci)) list.add(ci);
                } else {
                    List<Integer> fresh = new ArrayList<>();
                    fresh.add(ci);
                    byNumber.put(p.e164(), fresh);
                }
            }
        }
        List<String> numbers = new ArrayList<>(new TreeSet<>(byNumber.keySet()));
        List<UploadEntry> entries = new ArrayList<>();
        for (String e164 : numbers) entries.add(new UploadEntry(e164, List.copyOf(byNumber.get(e164))));
        PrepareStats stats = new PrepareStats(contacts.size(), considered, Math.max(0, contacts.size() - cap), seen, overLimit, invalid, landline, own, duplicate, numbers.size());
        return new Prepared(List.copyOf(numbers), List.copyOf(entries), chunk(numbers, o.batchSize() != null ? o.batchSize() : UPLOAD.BATCH_SIZE), stats);
    }

    // ───────────────────────── protecting numbers on the server ─────────────────────────

    /**
     * HMAC-SHA256 of the E.164 number with a secret "pepper" kept outside the database (key = pepper bytes, message = E.164 in UTF-8).
     * A plain hash is NOT enough: there are only about 10^10 phone numbers, so a plain hash can be reversed by trying them all.
     * Keep a version number so the pepper can be replaced. An empty pepper is refused (it would be no protection at all).
     */
    public static byte[] hmacNumber(String e164, byte[] pepper) {
        if (pepper == null || pepper.length == 0) throw new IllegalArgumentException("pepper must not be empty");
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(pepper, "HmacSHA256"));
            return mac.doFinal(e164.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }

    public static byte[] hmacNumber(String e164, String pepper) {
        return hmacNumber(e164, pepper.getBytes(StandardCharsets.UTF_8));
    }

    /** Lowercase hex, the form stored in {@code users.phone_hmac}. */
    public static String hmacNumberHex(String e164, String pepper) {
        return HexFormat.of().formatHex(hmacNumber(e164, pepper));
    }

    public static String hmacNumberHex(String e164, byte[] pepper) {
        return HexFormat.of().formatHex(hmacNumber(e164, pepper));
    }

    private static String digitsOnly(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') b.append(c);
        }
        return b.toString();
    }

    /** Show a number without exposing it: "+•••••••4567". */
    public static String maskPhone(String e164) {
        String d = digitsOnly(e164);
        return d.length() < 8 ? "\u2022\u2022\u2022\u2022" : "+" + "\u2022".repeat(d.length() - 4) + d.substring(d.length() - 4);
    }

    // ───────────────────────── stopping number harvesting ─────────────────────────

    public static boolean looksLikeEnumeration(Collection<String> e164s) {
        return looksLikeEnumeration(e164s, 50);
    }

    /** True when a big upload is mostly counting up through numbers (…4001, 4002, 4003). A real address book is not like that. */
    public static boolean looksLikeEnumeration(Collection<String> e164s, int minCount) {
        List<BigInteger> nums = new ArrayList<>();
        for (String x : e164s) {
            String d = digitsOnly(x);
            if (d.length() >= 7) nums.add(new BigInteger(d));
        }
        nums.sort(null);
        if (nums.size() < minCount) return false;
        int near = 0;
        BigInteger two = BigInteger.TWO;
        for (int i = 1; i < nums.size(); i++) if (nums.get(i).subtract(nums.get(i - 1)).compareTo(two) <= 0) near++;
        return (double) near / (nums.size() - 1) >= 0.5;
    }

    public static final class BUDGET {
        public static final int NEW_ACCOUNT_HOURS = 24;
        public static final int NEW_ACCOUNT_PER_DAY = 1000;
        public static final int PER_DAY = 5000;
        public static final int MAX_PER_REQUEST = 500;

        private BUDGET() {
        }
    }

    public record BudgetInput(double accountAgeHours, long uploadedLast24h, long requested, boolean flaggedEnumeration) {
    }

    public enum BudgetWhy {
        OK("ok"), FLAGGED("flagged"), DAILY_CAP("daily_cap"), REQUEST_CAP("request_cap");

        private final String wire;

        BudgetWhy(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    public record BudgetResult(long allowed, BudgetWhy why) {
    }

    /** How many numbers of this request may be looked up now. New accounts get less. A flagged account gets nothing. */
    public static BudgetResult uploadBudget(BudgetInput c) {
        if (c.flaggedEnumeration()) return new BudgetResult(0, BudgetWhy.FLAGGED);
        long cap = c.accountAgeHours() < BUDGET.NEW_ACCOUNT_HOURS ? BUDGET.NEW_ACCOUNT_PER_DAY : BUDGET.PER_DAY;
        long remaining = Math.max(0, cap - Math.max(0, c.uploadedLast24h()));
        long requested = Math.max(0, c.requested());
        long allowed = Math.min(Math.min(requested, remaining), BUDGET.MAX_PER_REQUEST);
        if (allowed == requested) return new BudgetResult(allowed, BudgetWhy.OK);
        return new BudgetResult(allowed, remaining <= BUDGET.MAX_PER_REQUEST ? BudgetWhy.DAILY_CAP : BudgetWhy.REQUEST_CAP);
    }

    // ───────────────────────── who may be shown as a match ─────────────────────────

    public enum Discoverability {
        EVERYONE, MUTUAL, NOBODY;

        public String wire() {
            return name().toLowerCase(Locale.ROOT);
        }

        /** Null for an unknown value. */
        public static Discoverability fromWire(String s) {
            for (Discoverability d : values()) if (d.wire().equals(s)) return d;
            return null;
        }
    }

    public record MatchCandidate(
            boolean isSelf, boolean suspended, boolean blockedEitherWay, boolean alreadyFollowing, boolean requestPending,
            boolean ageGroupMismatch, Discoverability discoverability, boolean candidateHasViewerNumber, boolean dismissed) {
    }

    public enum MatchRefusal {
        SELF("self"), SUSPENDED("suspended"), BLOCKED("blocked"), ALREADY_FOLLOWING("already_following"), REQUESTED("requested"),
        AGE_MISMATCH("age_mismatch"), NOBODY("nobody"), NOT_MUTUAL("not_mutual"), DISMISSED("dismissed");

        private final String wire;

        MatchRefusal(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    /** Null = may be shown. Otherwise the first reason it may not. "mutual" means the other person also has the viewer's number saved. */
    public static MatchRefusal matchRefusal(MatchCandidate c) {
        if (c.isSelf()) return MatchRefusal.SELF;
        if (c.suspended()) return MatchRefusal.SUSPENDED;
        if (c.blockedEitherWay()) return MatchRefusal.BLOCKED;
        if (c.alreadyFollowing()) return MatchRefusal.ALREADY_FOLLOWING;
        if (c.requestPending()) return MatchRefusal.REQUESTED;
        if (c.ageGroupMismatch()) return MatchRefusal.AGE_MISMATCH;
        if (c.discoverability() == Discoverability.NOBODY) return MatchRefusal.NOBODY;
        if (c.discoverability() == Discoverability.MUTUAL && !c.candidateHasViewerNumber()) return MatchRefusal.NOT_MUTUAL;
        if (c.dismissed()) return MatchRefusal.DISMISSED;
        return null;
    }

    /** What new accounts get as "who can find me by my number". Minors are never found by number. */
    public static Discoverability defaultDiscoverability(AgeGroup ageGroup, Discoverability adultDefault) {
        return ageGroup == AgeGroup.MINOR ? Discoverability.NOBODY : adultDefault;
    }

    public static Discoverability defaultDiscoverability(AgeGroup ageGroup) {
        return defaultDiscoverability(ageGroup, Discoverability.EVERYONE);
    }

    // ───────────────────────── the "who to follow" step ─────────────────────────

    public record StarterCandidate(String id) {
    }

    public enum StarterSource {
        CONTACT, INTEREST, POPULAR;

        public String wire() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** {@code topic} is set only for {@link StarterSource#INTEREST}. */
    public record StarterItem(String id, StarterSource source, String topic) {
    }

    /** {@code excludeIds}, {@code limit}, {@code maxContacts}, {@code minPopular} may be null (defaults 0 ids, 30, 12, 6). */
    public record StarterInput(
            List<StarterCandidate> contacts, Map<String, List<StarterCandidate>> byTopic, List<String> topicOrder, List<StarterCandidate> popular,
            Set<String> excludeIds, Integer limit, Integer maxContacts, Integer minPopular) {
    }

    /** Contacts first (capped), then one account per chosen topic in turn, then popular accounts. No duplicates. The caller has already removed blocked, private, minor-mismatch and followed accounts. */
    public static List<StarterItem> buildStarterFollowList(StarterInput i) {
        int limit = i.limit() != null ? i.limit() : 30;
        int maxContacts = i.maxContacts() != null ? i.maxContacts() : 12;
        int minPopular = i.minPopular() != null ? i.minPopular() : 6;
        Set<String> seen = new HashSet<>(i.excludeIds() != null ? i.excludeIds() : Set.of());
        List<StarterItem> out = new ArrayList<>();
        int nContacts = 0;
        for (StarterCandidate c : i.contacts()) {
            if (nContacts >= maxContacts) break;
            if (take(seen, out, limit, new StarterItem(c.id(), StarterSource.CONTACT, null))) nContacts++;
        }
        Set<String> popularFreeIds = new HashSet<>();            // keep room for popular accounts only if there are some
        for (StarterCandidate c : i.popular()) if (!seen.contains(c.id())) popularFreeIds.add(c.id());
        int topicRoom = Math.max(0, limit - Math.min(minPopular, popularFreeIds.size()) - out.size());
        Map<String, Integer> cursor = new HashMap<>();
        int added = 0;
        boolean progressed = true;
        while (added < topicRoom && progressed) {
            progressed = false;
            for (String t : i.topicOrder()) {
                if (added >= topicRoom) break;
                List<StarterCandidate> list = i.byTopic().getOrDefault(t, List.of());
                int p = cursor.getOrDefault(t, 0);
                while (p < list.size() && seen.contains(list.get(p).id())) p++;
                if (p < list.size()) {
                    take(seen, out, limit, new StarterItem(list.get(p).id(), StarterSource.INTEREST, t));
                    added++;
                    progressed = true;
                    p++;
                }
                cursor.put(t, p);
            }
        }
        for (StarterCandidate c : i.popular()) take(seen, out, limit, new StarterItem(c.id(), StarterSource.POPULAR, null));
        return out;
    }

    private static boolean take(Set<String> seen, List<StarterItem> out, int limit, StarterItem item) {
        if (seen.contains(item.id()) || out.size() >= limit) return false;
        seen.add(item.id());
        out.add(item);
        return true;
    }

    // ───────────────────────── which contacts screen to show ─────────────────────────

    public enum Platform {
        IOS, ANDROID, WEB;

        public static Platform fromWire(String s) {
            return valueOf(s.toUpperCase(Locale.ROOT));
        }
    }

    public enum PermissionStatus {
        NOT_DETERMINED, LIMITED, AUTHORIZED, DENIED, RESTRICTED;

        public static PermissionStatus fromWire(String s) {
            return valueOf(s.toUpperCase(Locale.ROOT));
        }
    }

    /** Android only: PICKER = no permission needed (default). READ_CONTACTS = the app declared READ_CONTACTS to Google Play and was approved. */
    public enum AndroidMode {
        PICKER, READ_CONTACTS;

        public static AndroidMode fromWire(String s) {
            return valueOf(s.toUpperCase(Locale.ROOT));
        }
    }

    public enum ContactsAction {
        SHOW_EXPLAINER, REQUEST_PERMISSION, SYNC, SYNC_AND_OFFER_MORE, OPEN_PICKER, MANUAL_ONLY, MANUAL_WITH_SETTINGS_HINT;

        public String wire() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** {@code androidMode} may be null (= PICKER). */
    public record ContactsPlanInput(Platform platform, PermissionStatus status, boolean explainerAccepted, AndroidMode androidMode) {
    }

    /** One decision for the whole contacts step. Never ask again after "denied": show a hint the person can tap. Always keep a way to continue without contacts. */
    public static ContactsAction contactsAction(ContactsPlanInput i) {
        if (i.platform() == Platform.WEB) return ContactsAction.MANUAL_ONLY;
        if (i.status() == PermissionStatus.RESTRICTED) return ContactsAction.MANUAL_ONLY;
        if (i.platform() == Platform.IOS) {
            if (i.status() == PermissionStatus.AUTHORIZED) return i.explainerAccepted() ? ContactsAction.SYNC : ContactsAction.SHOW_EXPLAINER;
            if (i.status() == PermissionStatus.LIMITED) return i.explainerAccepted() ? ContactsAction.SYNC_AND_OFFER_MORE : ContactsAction.SHOW_EXPLAINER;
            if (i.status() == PermissionStatus.DENIED) return ContactsAction.MANUAL_WITH_SETTINGS_HINT;
            return i.explainerAccepted() ? ContactsAction.REQUEST_PERMISSION : ContactsAction.SHOW_EXPLAINER;
        }
        AndroidMode mode = i.androidMode() != null ? i.androidMode() : AndroidMode.PICKER;
        if (mode == AndroidMode.PICKER) return i.explainerAccepted() ? ContactsAction.OPEN_PICKER : ContactsAction.SHOW_EXPLAINER;
        if (i.status() == PermissionStatus.AUTHORIZED) return i.explainerAccepted() ? ContactsAction.SYNC : ContactsAction.SHOW_EXPLAINER;
        if (i.status() == PermissionStatus.DENIED) return ContactsAction.OPEN_PICKER;
        return i.explainerAccepted() ? ContactsAction.REQUEST_PERMISSION : ContactsAction.SHOW_EXPLAINER;
    }
}
