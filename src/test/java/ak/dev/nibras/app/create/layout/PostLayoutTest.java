package ak.dev.nibras.app.create.layout;

import ak.dev.nibras.app.post.dto.PostLayoutDto;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PostLayoutTest {

    @Test
    void roundTripKeepsTheLayoutAndEveryItemsChoices() {
        PostLayoutDto layout = new PostLayoutDto("CAROUSEL", "FIRST", 0.8, 3);
        List<PostLayout.ItemLayout> items = List.of(new PostLayout.ItemLayout("FIT", 0.5, 0.5, null),
                new PostLayout.ItemLayout("FILL", 0.25, 0.75, "A sunset over the hills"));
        PostLayout.Stored back = PostLayout.parse(PostLayout.toJson(layout, items));
        assertThat(back).isNotNull();
        assertThat(back.layout()).isEqualTo(layout);
        assertThat(back.items()).hasSize(2);
        assertThat(back.item(1).fitMode()).isEqualTo("FILL");
        assertThat(back.item(1).focal().x()).isEqualTo(0.25);
        assertThat(back.item(1).focal().y()).isEqualTo(0.75);
        assertThat(back.item(1).altText()).isEqualTo("A sunset over the hills");
        assertThat(back.item(0).altText()).isNull();
    }

    @Test
    void altTextWithQuotesArabicKurdishAndEmojiSurvives() {
        String alt = "\"قەڵا\" و ڕێگا — وێنەیەکی جوان 😀 \\ ' ";
        PostLayout.Stored back = PostLayout.parse(PostLayout.toJson(new PostLayoutDto("SINGLE", "FIRST", 1.0, 1),
                List.of(new PostLayout.ItemLayout("FIT", 0.5, 0.5, alt))));
        assertThat(back.item(0).altText()).isEqualTo(alt);
    }

    @Test
    void aPostCreatedBeforeTheCreateFlowHasNoLayout() {
        assertThat(PostLayout.parse(null)).isNull();
        assertThat(PostLayout.parse("")).isNull();
        assertThat(PostLayout.parse("   ")).isNull();
    }

    @Test
    void malformedStoredJsonReadsAsNoLayoutNeverAsAnError() {
        assertThat(PostLayout.parse("{not json")).isNull();
        assertThat(PostLayout.parse("[]")).isNull();
        assertThat(PostLayout.parse("{\"unrelated\":1}")).isNull();
    }

    @Test
    void anItemIndexOutsideTheListIsSimplyNull() {
        PostLayout.Stored s = PostLayout.parse(PostLayout.toJson(new PostLayoutDto("SINGLE", "FIRST", 1.0, 1),
                List.of(new PostLayout.ItemLayout("FIT", null, null, null))));
        assertThat(s.item(5)).isNull();
        assertThat(s.item(-1)).isNull();
        assertThat(s.item(0).focal()).isNull();
    }

    @Test
    void aNullFrameRatioIsKept() {
        PostLayout.Stored s = PostLayout.parse(PostLayout.toJson(new PostLayoutDto("CAROUSEL", "FIRST", null, 1), List.of()));
        assertThat(s.layout().frameRatio()).isNull();
    }
}
