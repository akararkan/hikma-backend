package ak.dev.nibras.app.post.actions;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The per-type field matrix of PATCH /posts/{id}: what each post type may change, and the 400 FIELD_NOT_EDITABLE for the rest. */
class PostEditPolicyTest {

    static final ObjectMapper JSON = new ObjectMapper();

    static PostByIdEntity post(String type, String... mediaTypes) {
        return PostByIdEntity.builder().id(UUID.randomUUID()).authorId(UUID.randomUUID()).postType(type).status("PUBLISHED")
                .mediaUrls(List.of(mediaTypes.length == 0 ? new String[0] : new String[]{"/api/v1/media/a/1.webp"}))
                .mediaTypes(List.of(mediaTypes)).thumbnailUrl("/api/v1/media/a/t.webp").audioTrackUrl("/a.mp3").audioTrackName("a").build();
    }

    static JsonNode body(String json) {
        try { return JSON.readTree(json); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    @SuppressWarnings("unchecked")
    static List<String> rejected(PostByIdEntity p, String json) {
        try {
            PostEditPolicy.parse(p, body(json));
            return List.of();
        } catch (BadRequestException e) {
            assertThat(e.getErrorCode()).isEqualTo("FIELD_NOT_EDITABLE");
            return (List<String>) e.getDetails().get("fields");
        }
    }

    // ── text-like posts ───────────────────────────────────────────────────

    @Test
    void aTextPostChangesWordsVisibilityCommentsAndTopic() {
        var parsed = PostEditPolicy.parse(post("TEXT"), body("""
                {"caption":"new","visibility":"ONLY_ME","commentsOff":true,"topicId":3}"""));
        assertThat(parsed.command().textContent()).isEqualTo("new");
        assertThat(parsed.command().visibility()).isEqualTo("ONLY_ME");
        assertThat(parsed.command().topicId()).isEqualTo(3);
        assertThat(parsed.commentsOff()).isTrue();
        assertThat(parsed.touched()).contains("text", "visibility", "commentsOff", "topic");
    }

    @Test
    void tagsAndMentionsAreRefusedOnEveryTypeBecauseTheyComeFromTheCaption() {
        for (String type : List.of("TEXT", "EMBEDDED", "REEL")) {
            assertThat(rejected(post(type), "{\"caption\":\"x #a @b\",\"tags\":[\"a\"],\"mentions\":[\"b\"]}")).as(type).containsExactlyInAnyOrder("tags", "mentions");
            assertThat(rejected(post(type), "{\"tags\":null}")).as(type + " null").containsExactly("tags");
        }
    }

    @Test
    void aLocationOutsideTheEarthIsRefused() {
        assertThatThrownBy(() -> PostEditPolicy.parse(post("EMBEDDED"), body("{\"locationLat\":91.5,\"locationLng\":10}")))
                .isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("INVALID_FIELD"));
        assertThatThrownBy(() -> PostEditPolicy.parse(post("EMBEDDED"), body("{\"locationLat\":10,\"locationLng\":-181}")))
                .isInstanceOf(BadRequestException.class);
        assertThat(PostEditPolicy.parse(post("EMBEDDED"), body("{\"locationLat\":-90,\"locationLng\":180}")).command().locationLat()).isEqualTo(-90.0);
    }

    @Test
    void textAliasesAreAccepted() {
        for (String key : List.of("textContent", "text", "content", "body", "caption")) {
            assertThat(PostEditPolicy.parse(post("TEXT"), body("{\"" + key + "\":\"x\"}")).command().textContent()).as(key).isEqualTo("x");
        }
    }

    @Test
    void aTextPostCannotTakeLocationLayoutMediaOrCover() {
        assertThat(rejected(post("TEXT"), "{\"location\":{\"name\":\"x\"},\"layout\":{},\"removeMediaId\":\"1\",\"coverUrl\":\"u\",\"text\":\"ok\"}"))
                .containsExactlyInAnyOrder("location", "layout", "removeMediaId", "coverUrl");
    }

    @Test
    void voiceAndRepostPostsAreTextLike() {
        for (String type : List.of("VOICE_POST", "REPOST")) {
            assertThat(rejected(post(type), "{\"caption\":\"x\",\"visibility\":\"PUBLIC\"}")).as(type).isEmpty();
            assertThat(rejected(post(type), "{\"location\":{\"name\":\"x\"}}")).as(type).containsExactly("location");
        }
    }

    // ── albums and video posts ────────────────────────────────────────────

    @Test
    void anAlbumAlsoTakesLocationLayoutAndOneImageRemoval() {
        PostByIdEntity album = post("EMBEDDED", "IMAGE");
        var parsed = PostEditPolicy.parse(album, body("""
                {"caption":"c","location":{"name":"Erbil","lat":36.2,"lng":44.0},"layout":{"mode":"GRID"},"removeMediaId":"abc"}"""));
        assertThat(parsed.command().locationName()).isEqualTo("Erbil");
        assertThat(parsed.command().locationLat()).isEqualTo(36.2);
        assertThat(parsed.command().removeMediaId()).isEqualTo("abc");
        assertThat(parsed.layout()).isNotNull();
    }

    @Test
    void aCoverIsOnlyForPostsWithAVideo() {
        assertThat(rejected(post("EMBEDDED", "IMAGE"), "{\"coverUrl\":\"u\"}")).containsExactly("coverUrl");
        assertThat(rejected(post("EMBEDDED", "VIDEO"), "{\"coverUrl\":\"u\"}")).isEmpty();
    }

    @Test
    void locationCanBeClearedWithNull() {
        var parsed = PostEditPolicy.parse(post("EMBEDDED", "IMAGE"), body("{\"location\":null}"));
        assertThat(parsed.command().clearLocation()).isTrue();
    }

    // ── reels ─────────────────────────────────────────────────────────────

    @Test
    void aReelTakesCaptionCoverVisibilityAndCommentsButNotLocationOrLayout() {
        assertThat(rejected(post("REEL", "VIDEO"), "{\"caption\":\"x\",\"coverUrl\":\"u\",\"visibility\":\"PUBLIC\",\"commentsOff\":false}")).isEmpty();
        assertThat(rejected(post("REEL", "VIDEO"), "{\"location\":{\"name\":\"x\"},\"layout\":{},\"removeMediaId\":\"1\"}"))
                .containsExactlyInAnyOrder("location", "layout", "removeMediaId");
    }

    // ── locked and unknown fields: 400, the names only ────────────────────

    @Test
    void lockedFieldsThatChangeAnswer400WithTheNamesOnly() {
        PostByIdEntity p = post("EMBEDDED", "IMAGE");
        assertThat(rejected(p, "{\"mediaUrls\":[\"https://evil.example/x.jpg\"]}")).containsExactly("mediaUrls");
        assertThat(rejected(p, "{\"mediaTypes\":[\"VIDEO\"]}")).containsExactly("mediaTypes");
        assertThat(rejected(p, "{\"audioTrackUrl\":\"/other.mp3\",\"audioTrackName\":\"other\"}")).containsExactlyInAnyOrder("audioTrackUrl", "audioTrackName");
        assertThat(rejected(p, "{\"thumbnailUrl\":\"/x.jpg\"}")).containsExactly("thumbnailUrl");
    }

    @Test
    void unknownFieldsAreRefusedNotIgnored() {
        assertThat(rejected(post("TEXT"), "{\"caption\":\"x\",\"status\":\"PUBLISHED\",\"likes\":1000,\"postType\":\"REEL\",\"createdAt\":\"2020-01-01\"}"))
                .containsExactlyInAnyOrder("status", "likes", "postType", "createdAt");
    }

    @Test
    void theErrorNeverEchoesValuesOrOddKeys() {
        List<String> names = rejected(post("TEXT"), "{\"a b <script>\":\"secret value\"}");
        assertThat(names).containsExactly("?");
        assertThat(names.toString()).doesNotContain("secret").doesNotContain("script");
    }

    @Test
    void nothingIsAppliedWhenAnyFieldIsRefused() {
        assertThatThrownBy(() -> PostEditPolicy.parse(post("TEXT"), body("{\"caption\":\"fine\",\"mediaUrls\":[\"x\"]}")))
                .isInstanceOf(BadRequestException.class);
    }

    // ── tolerances for old clients ────────────────────────────────────────

    @Test
    void aWholePostEchoedBackUnchangedIsAcceptedAsNoOpsForTheLockedFields() {
        PostByIdEntity p = post("EMBEDDED", "IMAGE");
        var parsed = PostEditPolicy.parse(p, body("""
                {"mediaUrls":["/api/v1/media/a/1.webp"],"mediaTypes":["IMAGE"],"thumbnailUrl":"/api/v1/media/a/t.webp",
                 "audioTrackUrl":"/a.mp3","audioTrackName":"a","caption":"edited"}"""));
        assertThat(parsed.command().textContent()).isEqualTo("edited");
    }

    @Test
    void aUserIdInTheBodyIsIgnored() {
        var parsed = PostEditPolicy.parse(post("TEXT"), body("{\"userId\":\"" + UUID.randomUUID() + "\",\"authorId\":\"" + UUID.randomUUID() + "\",\"id\":\"x\",\"caption\":\"x\"}"));
        assertThat(parsed.command().textContent()).isEqualTo("x");
    }

    @Test
    void anEmptyBodyOrOnlyNullsChangesNothing() {
        assertThat(PostEditPolicy.parse(post("TEXT"), body("{}")).isEmpty()).isTrue();
        assertThat(PostEditPolicy.parse(post("TEXT"), body("{\"caption\":null,\"visibility\":null}")).isEmpty()).isTrue();
    }

    // ── shapes ────────────────────────────────────────────────────────────

    @Test
    void wrongShapesAreRefusedWithTheFieldName() {
        assertThatThrownBy(() -> PostEditPolicy.parse(post("TEXT"), body("{\"caption\":5}")))
                .isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("INVALID_FIELD"));
        assertThatThrownBy(() -> PostEditPolicy.parse(post("TEXT"), body("{\"commentsOff\":\"yes\"}"))).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> PostEditPolicy.parse(post("TEXT"), body("[1,2]"))).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> PostEditPolicy.parse(post("TEXT"), null)).isInstanceOf(BadRequestException.class);
        assertThat(Map.of()).isEmpty();
    }
}
