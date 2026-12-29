package ak.dev.nibras.app.media.image;

import ak.dev.nibras.app.media.image.ImageModel.Lane;
import ak.dev.nibras.app.media.image.ImageModel.Status;
import ak.dev.nibras.app.media.image.ImageModel.VariantResult;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * How a worker result moves an image through the state machine (spec §9.2–§9.3). Pure.
 *
 * <ul>
 *   <li>The FAST lane decides displayability: when the thumbnail, the medium and the large
 *       variants all exist the image is {@code READY} for display, even though AVIF and the
 *       rest are still being produced by the ENHANCE lane.</li>
 *   <li>A failed ENHANCE lane never takes a displayable image away: READY stays READY.</li>
 *   <li>{@code REJECTED} is permanent and terminal — never retried.</li>
 * </ul>
 */
public final class ImageResultPolicy {

    private ImageResultPolicy() { }

    /** The variants an image needs before it may be shown (§9.3 fast lane). */
    public static final Set<String> DISPLAY_REQUIRED = Set.of("THUMB", "MEDIUM", "LARGE");

    public static boolean displayable(List<VariantResult> have) {
        Set<String> names = new java.util.HashSet<>();
        for (VariantResult v : have) names.add(v.variant().toUpperCase());
        return names.containsAll(DISPLAY_REQUIRED);
    }

    /**
     * @param current        status now stored
     * @param lane           the lane that reported
     * @param resultStatus   OK | PARTIAL | REJECTED | FAILED
     * @param allVariants    every variant stored for this image and version INCLUDING this result's
     * @return the new status, or empty when the transition is not allowed (a stale or replayed message)
     */
    public static Optional<Status> next(Status current, Lane lane, String resultStatus, List<VariantResult> allVariants) {
        Status target = switch (resultStatus == null ? "" : resultStatus.toUpperCase()) {
            case "REJECTED" -> Status.REJECTED;
            case "FAILED" -> lane == Lane.FAST || !current.displayable() ? Status.FAILED : current;
            case "PARTIAL" -> displayable(allVariants) ? Status.READY : Status.PARTIAL;
            case "OK" -> displayable(allVariants) ? Status.READY : Status.PARTIAL;
            default -> null;
        };
        if (target == null) return Optional.empty();
        if (current == Status.REJECTED) return Optional.empty();                  // terminal
        // READY is never downgraded by a later, weaker report.
        if (current == Status.READY && target != Status.REJECTED && target != Status.READY) return Optional.of(Status.READY);
        return current.canMoveTo(target) ? Optional.of(target) : Optional.empty();
    }
}
