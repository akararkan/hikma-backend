package ak.dev.nibras.app.post.dto;

/**
 * How a post's media is framed in the feed (docs/create/CREATE_FLOW.md section 7.1). {@code null} on a post created before
 * the create flow: clients keep the old behavior for those.
 *
 * @param mode       {@code SINGLE}, {@code CAROUSEL}, {@code GRID} or {@code MOSAIC}
 * @param frameMode  {@code FIRST}, {@code TALLEST}, {@code SQUARE} or {@code LANDSCAPE}
 * @param frameRatio width / height of the feed frame, already clamped to the allowed range (clients reserve the box with it)
 * @param version    increments on every layout edit
 * @param arrangement GRID / MOSAIC only: how the tiles sit — {@code COLUMNS} (the first photo tall on the leading side, the
 *                    rest stacked beside it; two photos side by side), {@code ROWS} (the first photo wide on top, the rest in
 *                    a row under it; two photos one above the other), or {@code null} = the automatic arrangement every
 *                    client already draws (two: by shape; three: one big + two; four or more: a 2 x 2 grid). Additive
 *                    (2026-12-25): older clients ignore it and draw the automatic arrangement.
 */
public record PostLayoutDto(String mode, String frameMode, Double frameRatio, int version, String arrangement) {
    /** Without an arrangement (every carousel / single layout, and every post laid out before arrangements existed). */
    public PostLayoutDto(String mode, String frameMode, Double frameRatio, int version) {
        this(mode, frameMode, frameRatio, version, null);
    }
}
