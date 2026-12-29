package ak.dev.nibras.app.feed.ranking;

/**
 * A transparent first estimate of {@code Q(quality risk)} in 0..1 (spec §12, §20.4) from the visible text only:
 * link spam, shouting, repetition and engagement bait. It is deliberately conservative and cheap — real
 * moderation verdicts (held / removed posts) are an eligibility gate, not a score. Theological or scholarly
 * disagreement is never a risk signal (§20.4): nothing here looks at what is being argued, only at how spammy it is.
 */
public final class QualityRisk {

    private QualityRisk() { }

    public static double estimate(String text) {
        if (text == null || text.isBlank()) return 0.0;
        String t = text.length() > 2000 ? text.substring(0, 2000) : text;
        double risk = 0;

        int links = count(t, "http://") + count(t, "https://") + count(t, "www.");
        if (links >= 3) risk += 0.35 + Math.min(0.30, 0.1 * (links - 3));
        else if (links == 2 && t.length() < 120) risk += 0.25;

        int letters = 0, upper = 0;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (Character.isLetter(c)) { letters++; if (Character.isUpperCase(c)) upper++; }
        }
        if (letters >= 20 && upper > 0.7 * letters) risk += 0.20;       // SHOUTING (scripts without case are unaffected)

        if (hasRepetition(t)) risk += 0.30;

        String lower = t.toLowerCase();
        for (String bait : new String[]{"like and share", "share if you", "tag 3", "type amen", "follow me", "click the link",
                "free followers", "dm for", "earn money", "giveaway"}) {
            if (lower.contains(bait)) { risk += 0.25; break; }
        }
        int excl = count(t, "!") ;
        if (excl >= 6) risk += 0.10;
        return Math.min(1.0, risk);
    }

    private static boolean hasRepetition(String t) {
        String[] words = t.toLowerCase().split("\\s+");
        if (words.length < 8) return false;
        java.util.Map<String, Integer> freq = new java.util.HashMap<>();
        int max = 0;
        for (String w : words) {
            if (w.length() < 2) continue;
            int n = freq.merge(w, 1, Integer::sum);
            max = Math.max(max, n);
        }
        return max >= 6 && max > words.length * 0.4;
    }

    private static int count(String s, String sub) {
        int n = 0, from = 0;
        while ((from = s.indexOf(sub, from)) >= 0) { n++; from += sub.length(); }
        return n;
    }
}
