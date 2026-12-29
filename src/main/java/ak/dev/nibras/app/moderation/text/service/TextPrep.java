package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.moderation.text.rules.TextMod;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Two deliberate hardenings that sit IN FRONT of the ported {@link TextMod} functions, which stay exactly as Appendix A of the brief has them (and
 * {@code golden.json} stays valid): the brief wants one tested function, so the extra rules live here, in a small separately tested class.
 *
 * <p><b>1. Hidden characters ({@link #preClean}).</b> {@code TextMod.prepareText} removes a short list of invisible characters; every other format
 * character is later treated as a word separator, so one inserted U+061C (Arabic letter mark), U+2062 to U+2064 (invisible operators), U+FE0F
 * (variation selector), U+180E (Mongolian vowel separator), a tag character or U+3164 (Hangul filler, a letter) split a listed word in two and the
 * word list missed it. This step deletes every format character ({@code Cf}), the variation selectors, the Mongolian free variation selectors, the
 * Hangul and Khmer fillers and the combining grapheme joiner BEFORE the text is prepared and matched. The same step is applied to a word-list term, so
 * both sides fold the same way.</p>
 *
 * <p><b>2. Long text ({@link #prepare}).</b> {@code TextMod.prepareText} refuses more than 6000 code points ({@code too_long}); an advisory check may
 * refuse such input (BRIEF 6.1), but a WRITE may never skip the word list because of its length (chat takes 8000, Q&amp;A 10000, research 50000). For a
 * write the text is cut into windows that overlap by more than the longest listed term, the word list runs over every window, and the model and the
 * language see only the first window (the work is capped: the model's own cost is bounded by {@code MAX_CHUNKS}, and a model that fails stays fail-open).</p>
 */
public final class TextPrep {

    private TextPrep() {
    }

    /** Window size and overlap, in code points. The overlap is far above the longest listed term (80), so a word cut by a seam is whole in the next window. */
    public static final int WINDOW = 5000, OVERLAP = 200;
    /** More windows than this keep the first and the last half (about 300,000 code points are always read, both ends). */
    public static final int MAX_WINDOWS = 60;

    private static final Pattern HIDDEN = Pattern.compile(
            "[\\p{Cf}\\uFE00-\\uFE0F\\u180B-\\u180F\\u3164\\u115F\\u1160\\uFFA0\\u17B4\\u17B5\\u034F\\x{E0000}-\\x{E007F}\\x{E0100}-\\x{E01EF}]");

    /** One text ready for the pipeline: {@code text} is the first window (model, language, hash); {@code windows} are all windows (word list). */
    public record Prepared(String text, List<String> windows, boolean windowed) {
        static Prepared single(String text) {
            return new Prepared(text, List.of(text), false);
        }
    }

    /** Deletes the hidden and format characters. Null stays null. */
    public static String preClean(String s) {
        return s == null ? null : HIDDEN.matcher(s).replaceAll("");
    }

    /** The word-list folding of a term or a text, with the hidden characters gone first. */
    public static TextMod.Skeleton skeleton(String s) {
        return TextMod.normalizeForMatch(preClean(s));
    }

    /** For an advisory check, a name or a tag: the hardened step, still refusing {@code too_long} like the spec. */
    public static TextMod.Result<String> prepareShort(Object raw) {
        return TextMod.prepareText(raw instanceof String s ? preClean(s) : raw);
    }

    /**
     * For a write: never {@code too_long}. Empty text and a non-string are refused as in {@link TextMod#prepareText}.
     */
    public static TextMod.Result<Prepared> prepare(Object raw) {
        if (!(raw instanceof String str)) return new TextMod.Fail<>("not_text");
        String cleaned = preClean(str);
        TextMod.Result<String> whole = TextMod.prepareText(cleaned);
        if (whole.ok()) return new TextMod.Ok<>(Prepared.single(whole.value()));
        if (!"too_long".equals(whole.code())) return new TextMod.Fail<>(whole.code());

        int[] cp = cleaned.codePoints().toArray();
        List<int[]> spans = new ArrayList<>();
        int step = WINDOW - OVERLAP;
        for (int start = 0; start < cp.length; start += step) {
            int end = Math.min(cp.length, start + WINDOW);
            spans.add(new int[]{start, end});
            if (end == cp.length) break;
        }
        if (spans.size() > MAX_WINDOWS) {
            List<int[]> kept = new ArrayList<>(spans.subList(0, MAX_WINDOWS / 2));
            kept.addAll(spans.subList(spans.size() - MAX_WINDOWS / 2, spans.size()));
            spans = kept;
        }
        List<String> windows = new ArrayList<>();
        for (int[] sp : spans) {
            TextMod.Result<String> w = TextMod.prepareText(new String(cp, sp[0], sp[1] - sp[0]));
            if (w.ok()) windows.add(w.value());                    // a window that is only spaces has nothing to read
        }
        if (windows.isEmpty()) return new TextMod.Fail<>("empty");
        return new TextMod.Ok<>(new Prepared(windows.get(0), List.copyOf(windows), true));
    }
}
