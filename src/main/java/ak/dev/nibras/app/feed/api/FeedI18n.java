package ak.dev.nibras.app.feed.api;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The social-context microcopy catalog (spec §4.9). The server sends a key plus parameters; clients render with ICU
 * plural rules. English is complete. The Arabic, Sorani and Kurmanji strings for the five keys the spec drafts are
 * included VERBATIM as drafts — they MUST be reviewed by a native proofreader against the Kurdish Academy standard and
 * the project glossary before release, which is why every response carries {@code needsNativeReview=true}. Keys without
 * a reviewed translation fall back to English rather than to a machine-made guess.
 */
public final class FeedI18n {

    private FeedI18n() { }

    private static final Map<String, Map<String, String>> EN = new LinkedHashMap<>();
    private static final Map<String, Map<String, String>> DRAFT = new LinkedHashMap<>();

    static {
        String[][] verbs = {
                {"liked", "liked this", "liked this reel"}, {"reacted", "reacted to this", "reacted to this reel"},
                {"commented", "commented on this", "commented on this reel"}, {"replied", "replied to a comment", "replied on this reel"},
                {"shared", "shared this", "shared this reel"}, {"answered", "answered this question", "answered on this"}};
        Map<String, String> en = new LinkedHashMap<>();
        for (String[] v : verbs) {
            put(en, "social." + v[0], v[1]);
            put(en, "social.reel." + v[0], v[2]);
        }
        en.put("why.friend_liked", "{name} (who you follow) liked this.");
        en.put("why.friend_reacted", "{name} (who you follow) reacted to this.");
        en.put("why.friend_commented", "{name} (who you follow) commented on this.");
        en.put("why.friend_replied", "{name} (who you follow) replied in this thread.");
        en.put("why.friend_shared", "{name} (who you follow) shared this.");
        en.put("why.friend_answered", "{name} (who you follow) answered this question.");
        en.put("why.friend_reel_activity", "{name} (who you follow) engaged with this reel.");
        en.put("why.topic_match", "You've been reading about this topic.");
        en.put("why.followed_author", "You follow the author.");
        en.put("why.trending", "Popular among people reading about this.");
        en.put("why.new_content", "A new post we're showing a few people to see if it's useful.");
        en.put("why.recommended", "Suggested for you based on what you read.");
        en.put("why.control.show_fewer", "Show fewer posts like this");
        en.put("why.control.mute_topic", "Mute this topic");
        en.put("why.control.mute_friend_activity", "Mute friend activity from {name}");
        en.put("why.control.manage", "Manage feed preferences");
        en.put("feed.caught_up", "You're all caught up");
        en.put("feed.break_nudge", "You've been watching a while. Take a break?");
        EN.put("en", en);

        // Drafts straight from the spec table (§4.9) — pending native review.
        Map<String, String> ar = new LinkedHashMap<>();
        ar.put("social.liked.one", "أعجب {name} بهذا");
        ar.put("social.liked.two", "أعجب {a} و{b} بهذا");
        ar.put("social.liked.many", "أعجب {a} و{b} و{count} آخرين ممن تتابعهم بهذا");
        ar.put("social.commented.one", "علّق {name} على هذا");
        ar.put("social.shared.one", "شارك {name} هذا");
        Map<String, String> ckb = new LinkedHashMap<>();
        ckb.put("social.liked.one", "{name} ئەمەی پەسەند کرد");
        ckb.put("social.liked.two", "{a} و {b} ئەمەیان پەسەند کرد");
        ckb.put("social.liked.many", "{a}، {b} و {count} کەسی تر لەوانەی شوێنیان دەکەویت ئەمەیان پەسەند کرد");
        ckb.put("social.commented.one", "{name} سەرنجی لەسەر ئەمە نووسی");
        ckb.put("social.shared.one", "{name} ئەمەی هاوبەش کرد");
        Map<String, String> kmr = new LinkedHashMap<>();
        kmr.put("social.liked.one", "{name} ev hez kir");
        kmr.put("social.liked.two", "{a} û {b} ev hez kirin");
        kmr.put("social.liked.many", "{a}, {b} û {count} kesên din ên te dişopînî ev hez kirin");
        kmr.put("social.commented.one", "{name} li ser vê şîrove kir");
        kmr.put("social.shared.one", "{name} ev parve kir");
        DRAFT.put("ar", ar); DRAFT.put("ckb", ckb); DRAFT.put("kmr", kmr);
    }

    /** one / two / many forms of a verb; "many" names two people and counts the rest. */
    private static void put(Map<String, String> m, String base, String tail) {
        m.put(base + ".one", "{name} " + tail);
        m.put(base + ".two", "{a} and {b} " + tail);
        m.put(base + ".many", "{a}, {b} and {count} others you follow " + tail);
    }

    public static Map<String, Object> catalog(String lang) {
        String l = lang == null ? "en" : lang.toLowerCase();
        if (l.equals("ku") || l.equals("so")) l = "ckb";
        Map<String, String> out = new LinkedHashMap<>(EN.get("en"));
        Map<String, String> draft = DRAFT.get(l);
        if (draft != null) out.putAll(draft);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("language", DRAFT.containsKey(l) || l.equals("en") ? l : "en");
        res.put("needsNativeReview", !l.equals("en"));
        res.put("fallback", "en");
        res.put("strings", out);
        return res;
    }
}
