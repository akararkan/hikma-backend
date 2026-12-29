package ak.dev.nibras.app.create.layout;

import ak.dev.nibras.app.post.dto.PostLayoutDto;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The additive {@code arrangement} field reads from a PATCH body and is left out of nothing old (2026-12-25). */
class LayoutPatchJsonTest {

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void aPatchBodyCarriesTheArrangementAndOldBodiesStillRead() throws Exception {
        PostLayoutService.LayoutPatch p = json.readValue("{\"mode\":\"GRID\",\"arrangement\":\"ROWS\",\"items\":[{\"position\":0,\"fitMode\":\"FILL\"}]}",
                PostLayoutService.LayoutPatch.class);
        assertThat(p.mode()).isEqualTo("GRID");
        assertThat(p.arrangement()).isEqualTo("ROWS");
        assertThat(p.items()).hasSize(1);

        PostLayoutService.LayoutPatch old = json.readValue("{\"frameMode\":\"SQUARE\"}", PostLayoutService.LayoutPatch.class);
        assertThat(old.frameMode()).isEqualTo("SQUARE");
        assertThat(old.arrangement()).isNull();
    }

    @Test
    void theStoredJsonRoundTripsAndOlderRowsHaveNoArrangement() {
        String stored = PostLayout.toJson(new PostLayoutDto("MOSAIC", "FIRST", 1.0, 2, "COLUMNS"), java.util.List.of());
        assertThat(PostLayout.parse(stored).layout().arrangement()).isEqualTo("COLUMNS");
        String older = "{\"layout\":{\"mode\":\"GRID\",\"frameMode\":\"FIRST\",\"frameRatio\":1.0,\"version\":1},\"items\":[]}";
        assertThat(PostLayout.parse(older).layout().arrangement()).isNull();
        assertThat(PostLayout.toJson(new PostLayoutDto("GRID", "FIRST", 1.0, 1), java.util.List.of())).doesNotContain("arrangement");
    }
}
