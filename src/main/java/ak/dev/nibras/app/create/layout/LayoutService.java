package ak.dev.nibras.app.create.layout;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.create.CreateProperties;
import ak.dev.nibras.app.create.layout.MediaLayout.FrameMode;
import ak.dev.nibras.app.create.layout.MediaLayout.Item;
import ak.dev.nibras.app.create.layout.MediaLayout.Kind;
import ak.dev.nibras.app.create.layout.MediaLayout.Mode;
import ak.dev.nibras.app.create.layout.MediaLayout.Options;
import ak.dev.nibras.app.post.dto.PostLayoutDto;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;

/**
 * Validates a client's layout choice and resolves the {@code frameRatio} the server stores (spec section 6, never trusting the
 * client): the same pure {@link MediaLayout} the clients run. {@code LAYOUT_INVALID} when the choice does not fit the items.
 */
@Service
public class LayoutService {

    public static final int VERSION = 1;

    private final CreateProperties props;

    public LayoutService(CreateProperties props) { this.props = props; }

    /** A candidate item: {@code width} / {@code height} may be 0 while the upload has not told us yet. */
    public record Candidate(String mediaKind, int width, int height, Integer durationMs, String fitMode) { }

    /**
     * @param mode      requested layout mode, or null for the default
     * @param frameMode requested carousel frame rule, or null for FIRST
     * @param version   the version to stamp (1 for a new post, previous + 1 for an edit)
     * @return the resolved layout; {@code frameRatio} is null while any item still has an unknown size
     */
    public PostLayoutDto resolve(List<Candidate> items, String mode, String frameMode, int version) {
        return resolve(items, mode, frameMode, version, null);
    }

    /** The tile arrangements a GRID / MOSAIC layout may ask for ({@code AUTO} or absent = the automatic one). */
    public static final java.util.Set<String> ARRANGEMENTS = java.util.Set.of("COLUMNS", "ROWS");

    /**
     * As above, plus the tile {@code arrangement} ({@code COLUMNS} / {@code ROWS}; {@code AUTO} or null = automatic). It only
     * means something for GRID and MOSAIC, so any other mode stores none; an unknown value is {@code LAYOUT_INVALID}. It
     * never changes {@code frameRatio}: grid and mosaic frames are square either way.
     */
    public PostLayoutDto resolve(List<Candidate> items, String mode, String frameMode, int version, String arrangement) {
        String arr = arrangement == null || arrangement.isBlank() ? null : arrangement.trim().toUpperCase(Locale.ROOT);
        if (arr != null && !arr.equals("AUTO") && !ARRANGEMENTS.contains(arr)) throw invalid("Unknown arrangement " + arrangement + ".");
        if ("AUTO".equals(arr)) arr = null;
        PostLayoutDto base = resolveMode(items, mode, frameMode, version);
        if (base == null || arr == null || !("GRID".equals(base.mode()) || "MOSAIC".equals(base.mode()))) return base;
        return new PostLayoutDto(base.mode(), base.frameMode(), base.frameRatio(), base.version(), arr);
    }

    private PostLayoutDto resolveMode(List<Candidate> items, String mode, String frameMode, int version) {
        if (items == null || items.isEmpty()) return null;
        Mode m = parse(Mode.class, mode, "layout mode");
        FrameMode fm = parse(FrameMode.class, frameMode, "frame mode");
        int n = items.size();
        if (n == 1 && m != null && m != Mode.SINGLE) throw invalid("A single item can only use the SINGLE layout.");
        if (n > 1 && m == Mode.SINGLE) throw invalid("SINGLE needs exactly one item.");
        if (m == Mode.GRID && (n < 2 || n > 4)) throw invalid("GRID is for 2 to 4 items.");
        if (m == Mode.MOSAIC && n < 5) throw invalid("MOSAIC is for 5 or more items.");

        boolean sized = items.stream().allMatch(c -> c.width() > 0 && c.height() > 0);
        Mode effective = m != null ? m : (n == 1 ? Mode.SINGLE : Mode.CAROUSEL);
        FrameMode effectiveFrame = fm != null ? fm : FrameMode.FIRST;
        if (!sized) return new PostLayoutDto(effective.name(), effectiveFrame.name(), null, version);

        List<Item> in = items.stream().map(c -> new Item(
                "VIDEO".equalsIgnoreCase(c.mediaKind()) ? Kind.VIDEO : Kind.IMAGE, c.width(), c.height(),
                fit(c.fitMode()), c.durationMs())).toList();
        try {
            MediaLayout.Result r = MediaLayout.resolve(in, new Options(n == 1 ? null : effective, effectiveFrame, null),
                    props.getLayout().getReferenceWidth(), props.getLayout().getReferenceViewportHeight());
            return new PostLayoutDto(r.mode().name(), effectiveFrame.name(), r.frameRatio(), version);
        } catch (MediaLayout.LayoutException e) {
            throw invalid(e.getMessage());
        }
    }

    private static MediaLayout.Fit fit(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try { return MediaLayout.Fit.valueOf(raw.trim().toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException e) { throw invalid("Unknown fit mode " + raw + "."); }
    }

    private static <E extends Enum<E>> E parse(Class<E> type, String raw, String what) {
        if (raw == null || raw.isBlank()) return null;
        try { return Enum.valueOf(type, raw.trim().toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException e) { throw invalid("Unknown " + what + " " + raw + "."); }
    }

    private static BadRequestException invalid(String message) { return new BadRequestException(message, "LAYOUT_INVALID"); }
}
