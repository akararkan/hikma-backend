package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.feed.reels.ReelDtos.*;
import ak.dev.nibras.app.feed.reels.viewer.ReelViewerDtos.*;
import ak.dev.nibras.app.media.video.VideoCaptionService;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostCounterEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostCounterRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryByAuthorRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The reel item contract (spec §9.1): the viewer fields ride beside the legacy card fields in ONE JSON object, and
 * the enricher's privacy rules — archived / deleted-author reels vanish for others, hidden like counts read 0 for
 * others, owner status only for the creator, publishedAt backfilled once and never moved.
 */
@SuppressWarnings("unchecked")
class ReelItemContractTest {

    final UUID viewer = UUID.randomUUID(), creator = UUID.randomUUID(), reel = UUID.randomUUID();
    final Instant created = Instant.parse("2026-12-10T10:00:00Z");

    ReelMetaStore meta = mock(ReelMetaStore.class);
    PostByIdRepository posts = mock(PostByIdRepository.class);
    PostCounterRepository counters = mock(PostCounterRepository.class);
    StoryByAuthorRepository stories = mock(StoryByAuthorRepository.class);
    ReelItemEnricher enricher;
    ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule()).disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    @BeforeEach
    void setUp() {
        ObjectProvider<?> none = mock(ObjectProvider.class);
        ObjectProvider<VideoCaptionService> caps = mock(ObjectProvider.class);
        enricher = new ReelItemEnricher(meta, new ReelViewerProperties(), posts, counters, stories,
                (ObjectProvider) none, caps, (ObjectProvider) none, (ObjectProvider) none, (ObjectProvider) none, (ObjectProvider) none);
        PostByIdEntity p = new PostByIdEntity();
        p.setId(reel); p.setAuthorId(creator); p.setPostType("REEL"); p.setStatus("PUBLISHED"); p.setCreatedAt(created);
        p.setTextContent("Hello #مێژوو with @omar");
        when(posts.findAllById(anyIterable())).thenReturn(List.of(p));
        PostCounterEntity ce = new PostCounterEntity();
        ce.setPostId(reel); ce.setSaveCount(7L);
        when(counters.findAllById(anyIterable())).thenReturn(List.of(ce));
        when(meta.people(anyCollection())).thenReturn(Map.of(creator,
                new ReelMetaStore.Person(creator, "sara.k", "Sara‮ ✔", null, true, false, true)));
        when(meta.idsByHandle(anyCollection())).thenReturn(Map.of("omar", UUID.randomUUID()));
        when(stories.activeStories(creator)).thenReturn(List.of());
    }

    private ReelCard card() {
        return new ReelCard(reel, new Creator(creator, "Sara", null, true), new Video("h.m3u8", "v.mp4", 21_000, "p.jpg"),
                List.of(), "ckb", "Hello", new Counts(12400, 340, 58), true, false, null, List.of("FOLLOWED_CREATOR"), created);
    }

    private ReelMetaStore.Meta metaWith(Instant published, boolean hideLikes, Instant archived) {
        return new ReelMetaStore.Meta(reel, creator, published, null, null, null, hideLikes, "EVERYONE", true, false,
                List.of(), null, null, archived);
    }

    @Test
    void newFieldsAreFlattenedBesideTheLegacyOnes() throws Exception {
        when(meta.bulk(anyCollection())).thenReturn(Map.of(reel, metaWith(created, false, null)));
        ReelCard out = enricher.enrich(viewer, Set.of(creator), null, List.of(card())).get(0);
        JsonNode n = json.readTree(json.writeValueAsString(out));
        // legacy fields untouched
        assertThat(n.get("reelId").asText()).isEqualTo(reel.toString());
        assertThat(n.get("creator").get("displayName").asText()).isEqualTo("Sara");
        assertThat(n.get("likedByMe").asBoolean()).isTrue();
        // spec §9.1 fields at the same level
        assertThat(n.get("id").asText()).isEqualTo(reel.toString());
        assertThat(n.get("author").get("handle").asText()).isEqualTo("sara.k");
        assertThat(n.get("author").get("displayName").asText()).isEqualTo("Sara");      // override + fake badge removed
        assertThat(n.get("author").get("verified").asBoolean()).isTrue();
        assertThat(n.get("author").get("followState").asText()).isEqualTo("FOLLOWING");
        assertThat(n.get("publishedAt").asText()).isEqualTo("2026-12-10T10:00:00Z");
        assertThat(n.has("editedAt")).isTrue();
        assertThat(n.get("caption").asText()).contains("#مێژوو");
        assertThat(n.get("tags").get(0).asText()).isEqualTo("مێژوو");
        assertThat(n.get("mentions").get(0).get("handle").asText()).isEqualTo("omar");
        assertThat(n.get("counts").get("likes").asLong()).isEqualTo(12400);
        assertThat(n.get("counts").get("saves").asLong()).isEqualTo(7);
        assertThat(n.get("counts").has("reposts")).isTrue();
        assertThat(n.get("countsVisible").get("likes").asBoolean()).isTrue();
        assertThat(n.get("countsVisible").get("views").asBoolean()).isFalse();
        assertThat(n.get("viewer").get("liked").asBoolean()).isTrue();
        assertThat(n.get("permissions").get("download").asBoolean()).isFalse();
        assertThat(n.get("media").get("hlsUrl").asText()).isEqualTo("h.m3u8");
        assertThat(n.get("media").get("durationSec").asInt()).isEqualTo(21);
        assertThat(n.get("sound").get("authorHandle").asText()).isEqualTo("sara.k");
        assertThat(n.get("ownerStatus").isNull()).isTrue();                              // only the creator sees status
    }

    @Test
    void theViewersReactionRidesBesideTheLike() throws Exception {
        when(meta.bulk(anyCollection())).thenReturn(Map.of(reel, metaWith(created, false, null)));
        // no type store: a like reads as the plain heart
        assertThat(json.readTree(json.writeValueAsString(enricher.enrich(viewer, Set.of(), null, List.of(card())).get(0)))
                .path("viewer").path("reaction").asText()).isEqualTo("LIKE");

        ak.dev.nibras.app.feed.store.ReactionTypeStore types = mock(ak.dev.nibras.app.feed.store.ReactionTypeStore.class);
        when(types.forViewer(eq(viewer), anyCollection())).thenReturn(Map.of(reel, "LOVE"));
        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<ak.dev.nibras.app.feed.store.ReactionTypeStore> tp =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        when(tp.getIfAvailable()).thenReturn(types);
        enricher.setReactionTypes(tp);
        var node = json.readTree(json.writeValueAsString(enricher.enrich(viewer, Set.of(), null, List.of(card())).get(0)));
        assertThat(node.path("viewer").path("liked").asBoolean()).isTrue();
        assertThat(node.path("viewer").path("reaction").asText()).isEqualTo("LOVE");   // the fired heart
    }

    @Test
    void archivedReelsAndReelsOfGoneAuthorsVanishForOthersButNotForTheCreator() {
        when(meta.bulk(anyCollection())).thenReturn(Map.of(reel, metaWith(created, false, Instant.now())));
        assertThat(enricher.enrich(viewer, Set.of(), null, List.of(card()))).isEmpty();
        List<ReelCard> own = enricher.enrich(creator, Set.of(), null, List.of(card()));
        assertThat(own).hasSize(1);
        assertThat(own.get(0).ext().ownerStatus().state()).isEqualTo("PUBLISHED");

        when(meta.bulk(anyCollection())).thenReturn(Map.of(reel, metaWith(created, false, null)));
        when(meta.people(anyCollection())).thenReturn(Map.of(creator,
                new ReelMetaStore.Person(creator, "sara.k", "Sara", null, false, false, false)));   // suspended / deleted
        assertThat(enricher.enrich(viewer, Set.of(), null, List.of(card()))).isEmpty();
    }

    @Test
    void hiddenLikeCountsReadZeroForOthersButNotForTheCreator() {
        when(meta.bulk(anyCollection())).thenReturn(Map.of(reel, metaWith(created, true, null)));
        ReelCard other = enricher.enrich(viewer, Set.of(), null, List.of(card())).get(0);
        assertThat(other.counts().likes()).isZero();
        assertThat(other.ext().countsVisible().likes()).isFalse();
        ReelCard own = enricher.enrich(creator, Set.of(), null, List.of(card())).get(0);
        assertThat(own.counts().likes()).isEqualTo(12400);
    }

    @Test
    void publishedAtIsBackfilledOnceFromCreationAndNeverMoved() {
        when(meta.bulk(anyCollection())).thenReturn(Map.of()).thenReturn(Map.of(reel, metaWith(created, false, null)));
        ReelCard out = enricher.enrich(viewer, Set.of(), null, List.of(card())).get(0);
        verify(meta).backfillPublished(Map.of(reel, creator), Map.of(reel, created));
        assertThat(out.ext().publishedAt()).isEqualTo(created);
    }

    @Test
    void aFailingEnrichmentNeverDropsTheLegacyCards() {
        when(posts.findAllById(anyIterable())).thenThrow(new RuntimeException("cassandra down"));
        when(meta.bulk(anyCollection())).thenThrow(new RuntimeException("pg down"));
        when(meta.people(anyCollection())).thenThrow(new RuntimeException("pg down"));
        List<ReelCard> out = enricher.enrich(viewer, Set.of(), null, List.of(card()));
        assertThat(out).hasSize(1);
        assertThat(out.get(0).reelId()).isEqualTo(reel);
    }
}
