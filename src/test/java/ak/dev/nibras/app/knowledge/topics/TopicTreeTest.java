package ak.dev.nibras.app.knowledge.topics;

import ak.dev.nibras.app.knowledge.entity.Topic;
import ak.dev.nibras.app.knowledge.entity.TopicStatus;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TopicTreeTest {

    private static Topic topic(int id, Integer parent, String name, int order) {
        return Topic.builder().id(id).parentId(parent).nameEn(name).slug(Topic.slugOf(name)).sortOrder(order).build();
    }

    //   1 Law
    //   ├── 2 Fiqh
    //   │   └── 4 Zakat
    //   └── 3 Usul al-Fiqh
    //   5 History
    private final TopicTree tree = new TopicTree(List.of(
            topic(1, null, "Law", 0), topic(2, 1, "Fiqh", 1), topic(3, 1, "Usul al-Fiqh", 0),
            topic(4, 2, "Zakat", 0), topic(5, null, "History", 1)));

    @Test
    void findsByIdOrSlugAndOrdersChildren() {
        assertThat(tree.find("2").map(Topic::getNameEn)).contains("Fiqh");
        assertThat(tree.find("usul-al-fiqh").map(Topic::getId)).contains(3);
        assertThat(tree.find("missing")).isEmpty();
        assertThat(tree.childrenOf(1, t -> true)).extracting(Topic::getId).containsExactly(3, 2);
        assertThat(tree.childrenOf(null, t -> true)).extracting(Topic::getId).containsExactly(1, 5);
    }

    @Test
    void pathAndDescendants() {
        assertThat(tree.path(tree.get(4).orElseThrow())).extracting(Topic::getId).containsExactly(1, 2, 4);
        assertThat(tree.withDescendants(1, t -> true)).containsExactlyInAnyOrder(1, 2, 3, 4);
        assertThat(tree.withDescendants(1, t -> t.getId() != 2)).containsExactlyInAnyOrder(1, 3);
        assertThat(tree.height(1)).isEqualTo(3);
        assertThat(tree.height(4)).isEqualTo(1);
    }

    @Test
    void refusesCyclesAndTooDeepTrees() {
        assertThat(tree.placementProblem(2, 2)).contains("own parent");
        assertThat(tree.placementProblem(1, 4)).contains("own subtopics");
        assertThat(tree.placementProblem(null, 4)).contains("deeper");          // a 4th level
        assertThat(tree.placementProblem(2, 5)).isNull();                     // History > Fiqh > Zakat
        assertThat(tree.placementProblem(1, 5)).contains("deeper");           // History > Law > Fiqh > Zakat
        assertThat(tree.placementProblem(null, 3)).isNull();
        assertThat(tree.placementProblem(null, 99)).contains("does not exist");
    }

    @Test
    void slugsAreUrlSafeAndUnique() {
        assertThat(Topic.slugOf("Shafi'i Fiqh")).isEqualTo("shafi-i-fiqh");
        assertThat(Topic.slugOf("Ilm al-Rijāl")).isEqualTo("ilm-al-rijal");
        assertThat(Topic.slugOf("فقه")).isEqualTo("topic");
        assertThat(TopicHandlers.uniqueSlug(tree, "Fiqh")).isEqualTo("fiqh-2");
        assertThat(TopicHandlers.uniqueSlug(tree, "Tafsir")).isEqualTo("tafsir");
    }

    @Test
    void onlyApprovedPublicLiveTopicsAreUsable() {
        Topic t = topic(9, null, "New", 0);
        assertThat(t.isUsable()).isTrue();
        t.setStatus(TopicStatus.PENDING);
        assertThat(t.isUsable()).isFalse();
    }
}
