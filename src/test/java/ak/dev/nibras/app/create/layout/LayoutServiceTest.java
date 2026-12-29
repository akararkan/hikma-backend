package ak.dev.nibras.app.create.layout;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.create.CreateProperties;
import ak.dev.nibras.app.create.layout.LayoutService.Candidate;
import ak.dev.nibras.app.post.dto.PostLayoutDto;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The server resolves frameRatio from REAL sizes and refuses a layout that does not fit the items (never trusts the client). */
class LayoutServiceTest {

    LayoutService svc = new LayoutService(new CreateProperties());

    private static Candidate img(int w, int h) { return new Candidate("IMAGE", w, h, null, null); }
    private static Candidate vid(int w, int h) { return new Candidate("VIDEO", w, h, 10_000, null); }

    @Test
    void aSinglePhotoInsideTheRangeIsStoredExactlyAsItIs() {
        PostLayoutDto l = svc.resolve(List.of(img(800, 1000)), null, null, 1);
        assertThat(l.mode()).isEqualTo("SINGLE");
        assertThat(l.frameRatio()).isEqualTo(0.8);
        assertThat(l.version()).isEqualTo(1);
    }

    @Test
    void aTallPhotoIsFittedInsideThreeByFour() {
        assertThat(svc.resolve(List.of(img(1080, 1920)), null, null, 1).frameRatio()).isEqualTo(0.75);
    }

    @Test
    void severalItemsDefaultToACarouselWithTheFirstItemsShape() {
        PostLayoutDto l = svc.resolve(List.of(img(800, 1000), vid(1080, 1920), img(1000, 1000)), null, null, 1);
        assertThat(l.mode()).isEqualTo("CAROUSEL");
        assertThat(l.frameMode()).isEqualTo("FIRST");
        assertThat(l.frameRatio()).isEqualTo(0.8);
    }

    @Test
    void frameModesChangeTheRatio() {
        List<Candidate> items = List.of(img(1000, 1000), img(800, 1000), img(1920, 1080));
        assertThat(svc.resolve(items, null, "TALLEST", 1).frameRatio()).isEqualTo(0.8);
        assertThat(svc.resolve(items, null, "SQUARE", 1).frameRatio()).isEqualTo(1.0);
        assertThat(svc.resolve(items, null, "LANDSCAPE", 1).frameRatio()).isEqualTo(1.91);
    }

    @Test
    void gridNeedsTwoToFourAndMosaicFiveOrMore() {
        assertThat(svc.resolve(List.of(img(1, 1), img(1, 1)), "GRID", null, 1).mode()).isEqualTo("GRID");
        assertThat(svc.resolve(Collections.nCopies(5, img(1000, 1000)), "MOSAIC", null, 1).mode()).isEqualTo("MOSAIC");
        assertThatThrownBy(() -> svc.resolve(Collections.nCopies(5, img(1000, 1000)), "GRID", null, 1))
                .isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("LAYOUT_INVALID"));
        assertThatThrownBy(() -> svc.resolve(Collections.nCopies(4, img(1000, 1000)), "MOSAIC", null, 1))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void aSingleItemCannotBeAGridAndSeveralCannotBeSingle() {
        assertThatThrownBy(() -> svc.resolve(List.of(img(1000, 1000)), "GRID", null, 1)).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> svc.resolve(List.of(img(1, 1), img(1, 1)), "SINGLE", null, 1)).isInstanceOf(BadRequestException.class);
    }

    @Test
    void unknownModesAreRefused() {
        assertThatThrownBy(() -> svc.resolve(List.of(img(1000, 1000), img(1, 1)), "WALL", null, 1)).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> svc.resolve(List.of(img(1000, 1000), img(1, 1)), null, "BIGGEST", 1)).isInstanceOf(BadRequestException.class);
    }

    @Test
    void anOptionThatDoesNotFitTheItemIsRefused() {
        // PAN on a normal photo, EXPAND on a video
        assertThatThrownBy(() -> svc.resolve(List.of(new Candidate("IMAGE", 2000, 1000, null, "PAN")), null, null, 1))
                .isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("LAYOUT_INVALID"));
        assertThatThrownBy(() -> svc.resolve(List.of(new Candidate("VIDEO", 1080, 1920, 5000, "EXPAND")), null, null, 1))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void anUnknownSizeStillValidatesTheModeButLeavesTheRatioForLater() {
        PostLayoutDto l = svc.resolve(List.of(img(0, 0), img(0, 0)), "CAROUSEL", "SQUARE", 1);
        assertThat(l.frameRatio()).isNull();
        assertThat(l.mode()).isEqualTo("CAROUSEL");
        assertThat(l.frameMode()).isEqualTo("SQUARE");
        assertThatThrownBy(() -> svc.resolve(List.of(img(0, 0), img(0, 0)), "MOSAIC", null, 1)).isInstanceOf(BadRequestException.class);
    }

    @Test
    void noItemsMeansNoLayout() {
        assertThat(svc.resolve(List.of(), null, null, 1)).isNull();
        assertThat(svc.resolve(null, null, null, 1)).isNull();
    }

    @Test
    void theVersionIsStamped() {
        assertThat(svc.resolve(List.of(img(1000, 1000)), null, null, 7).version()).isEqualTo(7);
    }

    @Test
    void theClientNeverDecidesTheFrameRatio() {
        // whatever fit the client asked for, the ratio is inside the allowed range for single items
        for (String fit : new String[]{"FIT", "FILL"}) {
            for (int w : new int[]{300, 1000, 5000}) {
                PostLayoutDto l = svc.resolve(List.of(new Candidate("IMAGE", w, 1000, null, fit)), null, null, 1);
                assertThat(l.frameRatio()).isBetween(0.75, 1.91);
            }
        }
    }

    @Test
    void anArrangementOnlyRidesOnGridAndMosaicAndNeverChangesTheFrame() {
        var three = List.of(img(1200, 800), img(800, 1200), img(1000, 1000));
        var grid = svc.resolve(three, "GRID", null, 1, "rows");
        assertThat(grid.mode()).isEqualTo("GRID");
        assertThat(grid.arrangement()).isEqualTo("ROWS");
        assertThat(grid.frameRatio()).isEqualTo(svc.resolve(three, "GRID", null, 1).frameRatio());
        assertThat(svc.resolve(List.of(img(1200, 800), img(800, 1200)), "CAROUSEL", null, 1, "COLUMNS").arrangement()).isNull();
        assertThat(svc.resolve(List.of(img(1200, 800), img(800, 1200)), "GRID", null, 1, "AUTO").arrangement()).isNull();
        assertThatThrownBy(() -> svc.resolve(List.of(img(1200, 800), img(800, 1200)), "GRID", null, 1, "DIAGONAL"))
                .isInstanceOf(BadRequestException.class);
    }
}
