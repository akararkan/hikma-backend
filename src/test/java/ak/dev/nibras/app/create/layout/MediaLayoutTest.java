package ak.dev.nibras.app.create.layout;

import ak.dev.nibras.app.create.layout.MediaLayout.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * resolveMediaLayout against the shared golden vectors (docs/create/layout-vectors.json, authored by an independent
 * Python port): every row of spec §6.2–6.5, plus the boundaries the vectors alone do not make obvious.
 */
class MediaLayoutTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode vectors() throws Exception {
        try (InputStream in = MediaLayoutTest.class.getResourceAsStream("/create/layout-vectors.json")) {
            return JSON.readTree(in);
        }
    }

    @TestFactory
    Stream<DynamicTest> goldenVectors() throws Exception {
        JsonNode root = vectors();
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonNode c : root.get("cases")) {
            tests.add(DynamicTest.dynamicTest(c.get("name").asText(), () -> check(c)));
        }
        return tests.stream();
    }

    @Test
    void thereAreAtLeastThirtyVectors() throws Exception {
        assertThat(vectors().get("cases").size()).isGreaterThanOrEqualTo(30);
    }

    private static void check(JsonNode c) {
        JsonNode in = c.get("input");
        List<Item> items = new ArrayList<>();
        for (JsonNode i : in.get("items")) {
            items.add(new Item(Kind.valueOf(i.get("kind").asText()), i.get("width").asInt(), i.get("height").asInt(),
                    i.has("fitMode") ? Fit.valueOf(i.get("fitMode").asText()) : null,
                    i.has("durationMs") ? i.get("durationMs").asInt() : null));
        }
        JsonNode o = in.get("options");
        Options opts = new Options(
                o.has("mode") ? Mode.valueOf(o.get("mode").asText()) : null,
                o.has("frameMode") ? FrameMode.valueOf(o.get("frameMode").asText()) : null,
                o.has("option") ? Option.valueOf(o.get("option").asText()) : null);
        double cw = in.get("containerWidth").asDouble(), vh = in.get("viewportHeight").asDouble();

        if (c.has("expectedError")) {
            assertThatThrownBy(() -> MediaLayout.resolve(items, opts, cw, vh))
                    .isInstanceOfSatisfying(LayoutException.class, e -> assertThat(e.code()).isEqualTo(c.get("expectedError").asText()));
            return;
        }
        Result r = MediaLayout.resolve(items, opts, cw, vh);
        JsonNode e = c.get("expected");
        assertThat(r.mode().name()).as("mode").isEqualTo(e.get("mode").asText());
        assertThat(r.option().name()).as("option").isEqualTo(e.get("option").asText());
        assertThat(r.frameRatio()).as("frameRatio").isEqualTo(e.get("frameRatio").asDouble());
        assertThat(r.frameHeight()).as("frameHeight").isEqualTo(e.get("frameHeight").asDouble());
        assertThat(r.suggestReel()).as("suggestReel").isEqualTo(e.get("suggestReel").asBoolean());
        if (e.get("autoplayIndex").isNull()) assertThat(r.autoplayIndex()).as("autoplayIndex").isNull();
        else assertThat(r.autoplayIndex()).as("autoplayIndex").isEqualTo(e.get("autoplayIndex").asInt());
        JsonNode cells = e.get("cells");
        assertThat(r.cells()).as("cell count").hasSize(cells.size());
        for (int i = 0; i < cells.size(); i++) {
            JsonNode ec = cells.get(i);
            Cell cell = r.cells().get(i);
            String at = "cell " + i;
            assertThat(cell.index()).as(at + " index").isEqualTo(ec.get("index").asInt());
            assertThat(cell.fit()).as(at + " fit").isEqualTo(ec.get("fit").asText());
            assertThat(cell.backdrop()).as(at + " backdrop").isEqualTo(ec.get("backdrop").asText());
            assertThat(cell.fade()).as(at + " fade").isEqualTo(ec.get("fade").asBoolean());
            assertThat(cell.tapToExpand()).as(at + " tapToExpand").isEqualTo(ec.get("tapToExpand").asBoolean());
            if (ec.get("moreCount").isNull()) assertThat(cell.moreCount()).as(at + " more").isNull();
            else assertThat(cell.moreCount()).as(at + " more").isEqualTo(ec.get("moreCount").asInt());
            if (ec.get("panDistance").isNull()) assertThat(cell.panDistance()).as(at + " pan").isNull();
            else assertThat(cell.panDistance()).as(at + " pan").isEqualTo(ec.get("panDistance").asDouble());
            rect(at + " rect", cell.rect(), ec.get("rect"));
            rect(at + " part", cell.part(), ec.get("part"));
        }
    }

    private static void rect(String what, double[] actual, JsonNode expected) {
        if (expected.isNull()) { assertThat(actual).as(what).isNull(); return; }
        assertThat(actual).as(what).isNotNull().hasSize(4);
        for (int i = 0; i < 4; i++) assertThat(actual[i]).as(what + "[" + i + "]").isEqualTo(expected.get(i).asDouble());
    }

    // ── properties the vectors do not spell out ───────────────────────────────────

    @Test
    void anItemInsideTheRangeIsNeverCroppedOrFitted() {
        for (int w = 750; w <= 1910; w += 40) {
            Result r = MediaLayout.resolve(List.of(new Item(Kind.IMAGE, w, 1000)), Options.none(), 390, 844);
            assertThat(r.option()).isEqualTo(Option.ORIGINAL);
            assertThat(r.cells().get(0).backdrop()).isEqualTo("NONE");
            assertThat(r.frameRatio()).isEqualTo(MediaLayout.round4(w / 1000.0));
        }
    }

    @Test
    void theFrameRatioIsAlwaysInsideTheAllowedRangeExceptExpandAndSplit() {
        for (double r = 0.2; r < 6.0; r += 0.07) {
            int w = (int) Math.round(r * 1000);
            Result res = MediaLayout.resolve(List.of(new Item(Kind.IMAGE, w, 1000)), Options.none(), 390, 844);
            assertThat(res.frameRatio()).isBetween(MediaLayout.MIN_RATIO, MediaLayout.MAX_RATIO);
        }
    }

    @Test
    void expandNeverExceedsTheMaximumFrameHeight() {
        Result r = MediaLayout.resolve(List.of(new Item(Kind.IMAGE, 500, 3000)), new Options(null, null, Option.EXPAND), 390, 844);
        assertThat(r.frameHeight()).isLessThanOrEqualTo(0.8 * 844 + 0.05);
    }

    @Test
    void splitPartsStayInsideTheAllowedRangeAndCoverTheImage() {
        for (int h : new int[]{1500, 2000, 3000, 5000}) {
            Result r = MediaLayout.resolve(List.of(new Item(Kind.IMAGE, 500, h)), new Options(null, null, Option.SPLIT), 390, 844);
            assertThat(r.frameRatio()).isBetween(MediaLayout.MIN_RATIO, MediaLayout.MAX_RATIO);
            double covered = r.cells().stream().mapToDouble(c -> c.part()[3]).sum();
            assertThat(covered).isBetween(0.999, 1.001);
        }
    }

    @Test
    void anEmptyListIsInvalid() {
        assertThatThrownBy(() -> MediaLayout.resolve(List.of(), Options.none(), 390, 844)).isInstanceOf(LayoutException.class);
    }

    @Test
    void aSingleVideoOutsideTheRangeNeverGetsExpandOrPan() {
        for (Option o : new Option[]{Option.EXPAND, Option.PAN, Option.SPLIT}) {
            assertThatThrownBy(() -> MediaLayout.resolve(List.of(new Item(Kind.VIDEO, 1080, 1920)), new Options(null, null, o), 390, 844))
                    .isInstanceOf(LayoutException.class);
        }
    }
}
