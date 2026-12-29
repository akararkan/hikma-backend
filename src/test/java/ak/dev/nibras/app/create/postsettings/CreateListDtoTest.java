package ak.dev.nibras.app.create.postsettings;

import ak.dev.nibras.app.create.layout.PostLayout;
import ak.dev.nibras.app.create.postsettings.PostSettingsService.Settings;
import ak.dev.nibras.app.knowledge.service.KnowledgeVocabularyService;
import ak.dev.nibras.app.media.service.MediaVariantHydrator;
import ak.dev.nibras.app.media.service.MediaVariantHydrator.VariantSet;
import ak.dev.nibras.app.post.cassandra.entity.PostByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostCounterEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentCounterRepository;
import ak.dev.nibras.app.post.cassandra.repository.CommentReactionRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostCounterRepository;
import ak.dev.nibras.app.post.cassandra.repository.ReactionByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.SaveLookupRepository;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import ak.dev.nibras.app.post.dto.FeedItemResponse;
import ak.dev.nibras.app.post.dto.PostLayoutDto;
import ak.dev.nibras.app.post.dto.PostResponse;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What the list surfaces (profile grid and list, search results, feed) and the single post hand to clients since the create flow
 * (docs/create/CREATE_FLOW.md sections 6.1 and 7.1): layout and per-item media fields on every list item, the creator's settings,
 * and a hidden like count for everyone but the author. Also the cost: one repository read, one variant load and one settings
 * lookup per PAGE, never per item.
 */
class CreateListDtoTest {

    UserRepository users = mock(UserRepository.class);
    MediaVariantHydrator variants = mock(MediaVariantHydrator.class);
    PostByIdRepository byId = mock(PostByIdRepository.class);
    PostCounterRepository counters = mock(PostCounterRepository.class);
    PostSettingsService settings = mock(PostSettingsService.class);
    PostHydrator hydrator;

    final UUID author = UUID.randomUUID(), stranger = UUID.randomUUID();
    final UUID asset = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        hydrator = new PostHydrator(users, mock(KnowledgeVocabularyService.class), variants, byId, counters,
                mock(CommentCounterRepository.class), mock(ReactionByPostRepository.class), mock(CommentReactionRepository.class),
                mock(SaveLookupRepository.class));
        hydrator.setPostSettings(settings);
        when(users.findAllById(anySet())).thenReturn(List.of());
        when(users.findById(any())).thenReturn(Optional.empty());
        when(variants.load(any())).thenReturn(Map.of(asset,
                new VariantSet(Map.of("thumb", "https://cdn/t.webp"), false, 3000, 3750, null, "LEHV6nWB2yk8pyo0adR*.7kCMdnj", false, null, "#3b5b7a")));
        when(counters.findAllByPostIdIn(any())).thenAnswer(inv -> {
            List<PostCounterEntity> out = new java.util.ArrayList<>();
            for (UUID id : (java.util.Collection<UUID>) inv.getArgument(0)) {
                PostCounterEntity c = new PostCounterEntity();
                c.setPostId(id); c.setReactionCount(41L); c.setCommentCount(3L);
                out.add(c);
            }
            return out;
        });
    }

    @AfterEach
    void clear() { SecurityContextHolder.clearContext(); }

    static void signIn(UUID id) {
        SecurityContextHolder.clearContext();
        if (id == null) return;
        User u = User.builder().id(id).username("u").fname("F").lname("L").email("u@test.local").build();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(u, null, List.of()));
    }

    private PostByIdEntity post(String layoutJson) {
        PostByIdEntity p = new PostByIdEntity();
        p.setId(UUID.randomUUID());
        p.setAuthorId(author);
        p.setPostType("EMBEDDED");
        p.setStatus("PUBLISHED");
        p.setVisibility("PUBLIC");
        p.setTextContent("hello");
        p.setMediaUrls(List.of("https://cdn/a.webp"));
        p.setMediaTypes(List.of("IMAGE"));
        p.setMediaIds(List.of(asset.toString()));
        p.setCreatedAt(Instant.now());
        p.setLayoutJson(layoutJson);
        return p;
    }

    private static PostByAuthorEntity row(PostByIdEntity p) {
        return PostByAuthorEntity.builder().authorId(p.getAuthorId()).createdAt(p.getCreatedAt()).postId(p.getId())
                .postType("POST").textPreview("hello").mediaUrl("https://cdn/a.webp").build();
    }

    private String layout() {
        return PostLayout.toJson(new PostLayoutDto("CAROUSEL", "FIRST", 0.8, 1), List.of(new PostLayout.ItemLayout("FILL", 0.4, 0.6, "A photo")));
    }

    // ── layout + per-item media on list items ────────────────────────────────

    @Test
    void aProfileGridItemCarriesTheLayoutAndTheItemsShapeAndChoices() {
        PostByIdEntity p = post(layout());
        when(byId.findAllById(anySet())).thenReturn(List.of(p));
        when(settings.bulk(anyCollection())).thenReturn(Map.of());
        signIn(stranger);

        FeedItemResponse it = hydrator.hydrateProfileFeed(List.of(row(p))).get(0);

        assertThat(it.layout()).isEqualTo(new PostLayoutDto("CAROUSEL", "FIRST", 0.8, 1));
        assertThat(it.media()).hasSize(1);
        var m = it.media().get(0);
        assertThat(m.width()).isEqualTo(3000);
        assertThat(m.height()).isEqualTo(3750);
        assertThat(m.aspectRatio()).isEqualTo(0.8);
        assertThat(m.fitMode()).isEqualTo("FILL");
        assertThat(m.focal().x()).isEqualTo(0.4);
        assertThat(m.altText()).isEqualTo("A photo");
        assertThat(m.blurhash()).isEqualTo("LEHV6nWB2yk8pyo0adR*.7kCMdnj");
        assertThat(m.dominantColor()).isEqualTo("#3b5b7a");
        assertThat(it.commentsOff()).isFalse();
        assertThat(it.likeCountHidden()).isFalse();
        assertThat(it.reactionCount()).isEqualTo(41L);
    }

    @Test
    void searchResultsHydratedByIdCarryTheSameFields() {
        PostByIdEntity p = post(layout());
        when(byId.findAllById(anySet())).thenReturn(List.of(p));
        when(settings.bulk(anyCollection())).thenReturn(Map.of());
        signIn(stranger);

        FeedItemResponse it = hydrator.hydrateByIds(List.of(p.getId())).get(0);

        assertThat(it.layout()).isNotNull();
        assertThat(it.media().get(0).fitMode()).isEqualTo("FILL");
    }

    @Test
    void aPostFromBeforeTheCreateFlowKeepsItsOldShapeButStillReportsTheRealItemShape() {
        PostByIdEntity p = post(null);
        when(byId.findAllById(anySet())).thenReturn(List.of(p));
        when(settings.bulk(anyCollection())).thenReturn(Map.of());

        FeedItemResponse it = hydrator.hydrateProfileFeed(List.of(row(p))).get(0);

        assertThat(it.layout()).isNull();
        assertThat(it.media().get(0).fitMode()).isNull();
        assertThat(it.media().get(0).aspectRatio()).isEqualTo(0.8);       // the real shape comes from the asset
        assertThat(it.mediaUrl()).isEqualTo("https://cdn/a.webp");         // everything older clients read is unchanged
    }

    // ── the creator's settings ───────────────────────────────────────────────

    @Test
    void aHiddenLikeCountIsZeroForEveryoneButTheAuthor() {
        PostByIdEntity p = post(layout());
        when(byId.findAllById(anySet())).thenReturn(List.of(p));
        when(settings.bulk(anyCollection())).thenReturn(Map.of(p.getId(), new Settings(false, true, false)));

        signIn(stranger);
        FeedItemResponse seenByStranger = hydrator.hydrateProfileFeed(List.of(row(p))).get(0);
        assertThat(seenByStranger.likeCountHidden()).isTrue();
        assertThat(seenByStranger.reactionCount()).isZero();

        SecurityContextHolder.clearContext();
        FeedItemResponse seenAnonymously = hydrator.hydrateProfileFeed(List.of(row(p))).get(0);
        assertThat(seenAnonymously.likeCountHidden()).isTrue();

        signIn(author);
        FeedItemResponse seenByAuthor = hydrator.hydrateProfileFeed(List.of(row(p))).get(0);
        assertThat(seenByAuthor.likeCountHidden()).isFalse();
        assertThat(seenByAuthor.reactionCount()).isEqualTo(41L);          // the owner still sees the real number
    }

    @Test
    void commentsOffAndAllowDownloadAreExposedAndTheOtherCountsAreUntouched() {
        PostByIdEntity p = post(layout());
        when(byId.findAllById(anySet())).thenReturn(List.of(p));
        when(settings.bulk(anyCollection())).thenReturn(Map.of(p.getId(), new Settings(true, false, true)));
        signIn(stranger);

        FeedItemResponse it = hydrator.hydrateProfileFeed(List.of(row(p))).get(0);

        assertThat(it.commentsOff()).isTrue();
        assertThat(it.allowDownload()).isTrue();
        assertThat(it.commentCount()).isEqualTo(3L);                        // existing comments stay readable and counted
        assertThat(it.likeCountHidden()).isFalse();
    }

    @Test
    void theSinglePostAlsoCarriesTheSettingsAndHidesTheLikeCount() {
        PostByIdEntity p = post(layout());
        when(settings.bulk(anyCollection())).thenReturn(Map.of(p.getId(), new Settings(true, true, false)));
        when(counters.findByPostId(any())).thenAnswer(inv -> {
            PostCounterEntity c = new PostCounterEntity();
            c.setPostId(p.getId()); c.setReactionCount(41L);
            return Optional.of(c);
        });
        signIn(stranger);

        PostResponse r = hydrator.hydrate(p);

        assertThat(r.commentsOff()).isTrue();
        assertThat(r.likeCountHidden()).isTrue();
        assertThat(r.reactionCount()).isZero();
        assertThat(r.allowDownload()).isFalse();
    }

    @Test
    void aSettingsLookupFailureNeverBreaksAPage() {
        PostByIdEntity p = post(layout());
        when(byId.findAllById(anySet())).thenReturn(List.of(p));
        when(settings.bulk(anyCollection())).thenThrow(new RuntimeException("db down"));
        signIn(stranger);

        FeedItemResponse it = hydrator.hydrateProfileFeed(List.of(row(p))).get(0);

        assertThat(it.layout()).isNotNull();          // the page still renders, with the defaults
        assertThat(it.commentsOff()).isFalse();
        assertThat(it.likeCountHidden()).isFalse();
    }

    // ── the cost: per page, never per item ───────────────────────────────────

    @Test
    void aPageOfTwentyPostsCostsOneReadOneVariantLoadAndOneSettingsLookup() {
        List<PostByIdEntity> posts = new java.util.ArrayList<>();
        for (int i = 0; i < 20; i++) posts.add(post(layout()));
        when(byId.findAllById(anySet())).thenReturn(posts);
        when(settings.bulk(anyCollection())).thenReturn(Map.of());
        signIn(stranger);

        List<FeedItemResponse> out = hydrator.hydrateProfileFeed(posts.stream().map(CreateListDtoTest::row).toList());

        assertThat(out).hasSize(20);
        assertThat(out).allSatisfy(i -> assertThat(i.layout()).isNotNull());
        verify(byId, times(1)).findAllById(anySet());
        verify(variants, times(1)).load(any());
        verify(settings, times(1)).bulk(anyCollection());
        verify(counters, times(1)).findAllByPostIdIn(any());
    }
}
