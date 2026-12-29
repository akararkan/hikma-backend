package ak.dev.nibras.app.create.layout;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * {@code resolveMediaLayout(items, options, containerWidth, viewportHeight)} — the one pure function that decides how a
 * post's media is framed (docs/create/CREATE_FLOW.md §7.4, spec §6). No side effects, no platform code.
 *
 * <p>The composer preview and the real feed use the SAME function (the clients carry a port that is run against
 * {@code docs/create/layout-vectors.json}); the server runs this class to validate a job's layout and to store the
 * resolved {@code frameRatio}, so web, mobile and share cards agree.</p>
 *
 * <p>The rule: show the whole picture in its true shape. Nothing is ever cropped unless the user chose {@code FILL}.
 * A photo or video whose ratio is inside {@code [0.75, 1.91]} is shown exactly as it is.</p>
 */
public final class MediaLayout {

    private MediaLayout() { }

    /** Tallest frame (3:4) and widest frame (1.91:1) — owner decision §12.2. */
    public static final double MIN_RATIO = 0.75;
    public static final double MAX_RATIO = 1.91;
    /** Above this a wide item may be panned or split. */
    public static final double PAN_THRESHOLD = 2.5;
    /** A frame never exceeds this share of the visible viewport height. */
    public static final double MAX_FRAME_HEIGHT_SHARE = 0.8;
    /** Ratios closer than this to the frame ratio count as "the same shape" (no backdrop needed). */
    public static final double SAME_SHAPE_EPS = 0.01;
    /** Used when the caller has no measurement yet (the server resolving a stored frameRatio). */
    public static final double REFERENCE_WIDTH = 390;
    public static final double REFERENCE_VIEWPORT_HEIGHT = 844;
    /** A portrait video up to this long is suggested as a Reel (owner decision §12.9). */
    public static final int REEL_MAX_SECONDS = 90;

    public enum Kind { IMAGE, VIDEO }
    public enum Mode { SINGLE, CAROUSEL, GRID, MOSAIC }
    public enum FrameMode { FIRST, TALLEST, SQUARE, LANDSCAPE }
    /** How one item is treated. {@code ORIGINAL} is the result for an item already inside the range. */
    public enum Option { ORIGINAL, FIT, FILL, EXPAND, PAN, SPLIT }
    public enum Fit { FIT, FILL, EXPAND, PAN }

    /** @param fitMode the user's per-item choice (null = none); {@code durationMs} only matters for video */
    public record Item(Kind kind, int width, int height, Fit fitMode, Integer durationMs) {
        public Item(Kind kind, int width, int height) { this(kind, width, height, null, null); }
        public double ratio() { return height <= 0 ? 1.0 : (double) width / height; }
    }

    /** All fields nullable: {@code mode} defaults by item count, {@code frameMode} to FIRST, {@code option} to the item's fitMode / FIT. */
    public record Options(Mode mode, FrameMode frameMode, Option option) {
        public static Options none() { return new Options(null, null, null); }
    }

    /**
     * One drawn cell. {@code rect} is {@code [x, y, w, h]} in 0..1 of the frame (grid and mosaic only, otherwise null);
     * {@code part} is the source crop {@code [x, y, w, h]} in 0..1 of the image (SPLIT only).
     */
    public record Cell(int index, String fit, String backdrop, double[] rect, double[] part,
                       boolean fade, boolean tapToExpand, Integer moreCount, Double panDistance) { }

    public record Result(Mode mode, Option option, double frameRatio, double frameHeight, List<Cell> cells,
                         Integer autoplayIndex, boolean suggestReel) { }

    /** Stable error: {@code LAYOUT_INVALID}. */
    public static final class LayoutException extends RuntimeException {
        public LayoutException(String message) { super(message); }
        public String code() { return "LAYOUT_INVALID"; }
    }

    // ─────────────────────────────────────────────────────────────────────────────

    public static Result resolve(List<Item> items, Options options, double containerWidth, double viewportHeight) {
        if (items == null || items.isEmpty()) throw new LayoutException("A layout needs at least one item.");
        for (Item it : items) {
            if (it == null || it.kind() == null || it.width() <= 0 || it.height() <= 0) {
                throw new LayoutException("Every item needs a positive width and height.");
            }
        }
        Options o = options == null ? Options.none() : options;
        double cw = containerWidth > 0 ? containerWidth : REFERENCE_WIDTH;
        double vh = viewportHeight > 0 ? viewportHeight : REFERENCE_VIEWPORT_HEIGHT;
        return items.size() == 1 ? single(items.get(0), o, cw, vh) : multi(items, o, cw);
    }

    // ── one item ──────────────────────────────────────────────────────────────────

    private static Result single(Item it, Options o, double cw, double vh) {
        double r = it.ratio();
        boolean video = it.kind() == Kind.VIDEO;
        boolean inside = r >= MIN_RATIO && r <= MAX_RATIO;
        boolean tall = r < MIN_RATIO;
        boolean veryWide = r > PAN_THRESHOLD;

        if (o.mode() != null && o.mode() != Mode.SINGLE) {
            throw new LayoutException("A single item can only use the SINGLE layout.");
        }
        Option requested = o.option() != null ? o.option() : fromFit(it.fitMode());
        boolean suggestReel = video && tall && it.durationMs() != null && it.durationMs() <= REEL_MAX_SECONDS * 1000L;

        if (inside) {
            if (requested != null && requested != Option.ORIGINAL && requested != Option.FIT && requested != Option.FILL) {
                throw new LayoutException(requested + " only applies to an item outside 3:4 to 1.91:1.");
            }
            double fr = round4(r);
            return new Result(Mode.SINGLE, Option.ORIGINAL, fr, height(cw, fr),
                    List.of(cell(0, "FIT", "NONE", null, null, false, false, null, null)), video ? 0 : null, false);
        }

        Option opt = requested == null || requested == Option.ORIGINAL ? Option.FIT : requested;
        double frame = tall ? MIN_RATIO : MAX_RATIO;
        switch (opt) {
            case FIT -> {
                return new Result(Mode.SINGLE, Option.FIT, round4(frame), height(cw, frame),
                        List.of(cell(0, "FIT", "BLUR", null, null, false, video && tall, null, null)), video ? 0 : null, suggestReel);
            }
            case FILL -> {
                return new Result(Mode.SINGLE, Option.FILL, round4(frame), height(cw, frame),
                        List.of(cell(0, "FILL", "NONE", null, null, false, video && tall, null, null)), video ? 0 : null, suggestReel);
            }
            case EXPAND -> {
                if (!tall || video) throw new LayoutException("EXPAND only applies to a tall photo.");
                double h = Math.min(cw / r, MAX_FRAME_HEIGHT_SHARE * vh);
                return new Result(Mode.SINGLE, Option.EXPAND, round4(cw / h), round1(h),
                        List.of(cell(0, "FIT", "BLUR", null, null, true, false, null, null)), null, false);
            }
            case PAN -> {
                if (tall || !veryWide || video) throw new LayoutException("PAN only applies to a photo wider than 2.5:1.");
                double h = cw / MAX_RATIO;
                double distance = Math.max(0, h * r - cw);
                return new Result(Mode.SINGLE, Option.PAN, round4(MAX_RATIO), round1(h),
                        List.of(cell(0, "FILL", "NONE", null, null, false, false, null, round1(distance))), null, false);
            }
            case SPLIT -> {
                if (video) throw new LayoutException("SPLIT only applies to a photo.");
                if (!tall && !veryWide) throw new LayoutException("SPLIT needs a very tall or a very wide photo.");
                int n = tall ? (int) Math.ceil(MIN_RATIO / r) : (int) Math.ceil(r / MAX_RATIO);
                double partRatio = tall ? r * n : r / n;
                List<Cell> cells = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    double[] part = tall ? new double[]{0, round4((double) i / n), 1, round4(1.0 / n)}
                                         : new double[]{round4((double) i / n), 0, round4(1.0 / n), 1};
                    cells.add(cell(i, "FIT", "NONE", null, part, false, false, null, null));
                }
                return new Result(Mode.CAROUSEL, Option.SPLIT, round4(partRatio), height(cw, partRatio), cells, null, false);
            }
            default -> throw new LayoutException("Unsupported option " + opt);
        }
    }

    private static Option fromFit(Fit f) {
        if (f == null) return null;
        return switch (f) { case FIT -> Option.FIT; case FILL -> Option.FILL; case EXPAND -> Option.EXPAND; case PAN -> Option.PAN; };
    }

    // ── several items ─────────────────────────────────────────────────────────────

    private static Result multi(List<Item> items, Options o, double cw) {
        int n = items.size();
        Mode mode = o.mode() == null || o.mode() == Mode.SINGLE ? Mode.CAROUSEL : o.mode();
        if (o.mode() == Mode.SINGLE) throw new LayoutException("SINGLE needs exactly one item.");
        if (mode == Mode.GRID && (n < 2 || n > 4)) throw new LayoutException("GRID is for 2 to 4 items.");
        if (mode == Mode.MOSAIC && n < 5) throw new LayoutException("MOSAIC is for 5 or more items.");
        FrameMode fm = o.frameMode() == null ? FrameMode.FIRST : o.frameMode();

        if (mode == Mode.CAROUSEL) {
            double frame = switch (fm) {
                case FIRST -> clamp(items.get(0).ratio());
                case TALLEST -> clamp(items.stream().mapToDouble(Item::ratio).min().orElse(1.0));
                case SQUARE -> 1.0;
                case LANDSCAPE -> MAX_RATIO;
            };
            double fr = round4(frame);
            List<Cell> cells = new ArrayList<>();
            Integer autoplay = null;
            for (int i = 0; i < n; i++) {
                Item it = items.get(i);
                boolean same = Math.abs(it.ratio() - frame) <= SAME_SHAPE_EPS;
                String fit = it.fitMode() == Fit.FILL ? "FILL" : "FIT";
                String backdrop = "FIT".equals(fit) && !same ? "BLUR" : "NONE";
                cells.add(cell(i, fit, backdrop, null, null, false, false, null, null));
                if (autoplay == null && it.kind() == Kind.VIDEO) autoplay = i;
            }
            return new Result(Mode.CAROUSEL, Option.ORIGINAL, fr, height(cw, fr), cells, autoplay, false);
        }

        // grid / mosaic: unit-square frame, every cell filled
        List<double[]> rects = new ArrayList<>();
        int shown = n;
        if (mode == Mode.GRID) {
            switch (n) {
                case 2 -> {
                    boolean bothLandscape = items.get(0).ratio() >= 1 && items.get(1).ratio() >= 1;
                    if (bothLandscape) { rects.add(new double[]{0, 0, 1, 0.5}); rects.add(new double[]{0, 0.5, 1, 0.5}); }
                    else               { rects.add(new double[]{0, 0, 0.5, 1}); rects.add(new double[]{0.5, 0, 0.5, 1}); }
                }
                case 3 -> { rects.add(new double[]{0, 0, 0.5, 1}); rects.add(new double[]{0.5, 0, 0.5, 0.5}); rects.add(new double[]{0.5, 0.5, 0.5, 0.5}); }
                default -> { rects.add(new double[]{0, 0, 0.5, 0.5}); rects.add(new double[]{0.5, 0, 0.5, 0.5});
                             rects.add(new double[]{0, 0.5, 0.5, 0.5}); rects.add(new double[]{0.5, 0.5, 0.5, 0.5}); }
            }
        } else {
            shown = 4;
            rects.add(new double[]{0, 0, 0.5, 0.5}); rects.add(new double[]{0.5, 0, 0.5, 0.5});
            rects.add(new double[]{0, 0.5, 0.5, 0.5}); rects.add(new double[]{0.5, 0.5, 0.5, 0.5});
        }
        List<Cell> cells = new ArrayList<>();
        Integer autoplay = null;
        for (int i = 0; i < shown; i++) {
            Integer more = mode == Mode.MOSAIC && i == 3 ? n - 4 : null;
            cells.add(cell(i, "FILL", "NONE", rects.get(i), null, false, false, more, null));
            if (autoplay == null && items.get(i).kind() == Kind.VIDEO) autoplay = i;
        }
        return new Result(mode, Option.ORIGINAL, 1.0, height(cw, 1.0), cells, autoplay, false);
    }

    // ── helpers ───────────────────────────────────────────────────────────────────

    private static Cell cell(int i, String fit, String backdrop, double[] rect, double[] part,
                             boolean fade, boolean tapToExpand, Integer more, Double pan) {
        return new Cell(i, fit, backdrop, rect, part, fade, tapToExpand, more, pan);
    }

    public static double clamp(double r) { return Math.min(MAX_RATIO, Math.max(MIN_RATIO, r)); }
    private static double height(double cw, double ratio) { return round1(cw / ratio); }
    public static double round4(double v) { return Math.round(v * 10_000.0) / 10_000.0; }
    private static double round1(double v) { return Math.round(v * 10.0) / 10.0; }

    /** For log lines and error messages. */
    public static String describe(Result r) {
        return String.format(Locale.ROOT, "%s/%s ratio=%.4f cells=%d", r.mode(), r.option(), r.frameRatio(), r.cells().size());
    }
}
