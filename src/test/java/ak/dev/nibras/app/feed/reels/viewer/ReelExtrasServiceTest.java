package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.chat.service.MessageService;
import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.feed.FeedActions;
import ak.dev.nibras.app.feed.ranking.CommentOrdering;
import ak.dev.nibras.app.feed.reels.ReelDtos.*;
import ak.dev.nibras.app.feed.reels.ReelEngineService;
import ak.dev.nibras.app.feed.reels.viewer.ReelViewerDtos.*;
import ak.dev.nibras.app.feed.social.FeedSignals;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.CommentLookupRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostCounterRepository;
import ak.dev.nibras.app.post.cassandra.service.*;
import ak.dev.nibras.app.translation.TranslationProperties;
import ak.dev.nibras.app.translation.TranslationProvider;
import ak.dev.nibras.app.translation.TranslationProviders;
import ak.dev.nibras.app.translation.TranslationException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** v2 extras rules with collaborators mocked: share to story, collections on save, permissions, translation. */
@SuppressWarnings("unchecked")
class ReelExtrasServiceTest {

    final UUID viewer = UUID.randomUUID(), creator = UUID.randomUUID(), reel = UUID.randomUUID();

    ReelEngineService engine = mock(ReelEngineService.class);
    ReelMetaStore meta = mock(ReelMetaStore.class);
    CassandraSaveService saves = mock(CassandraSaveService.class);
    CassandraPostService posts = mock(CassandraPostService.class);
    CassandraStoryService stories = mock(CassandraStoryService.class);
    ReelSharePageController sharePage = mock(ReelSharePageController.class);
    SaveCollectionService collections = mock(SaveCollectionService.class);
    PostCounterRepository counters = mock(PostCounterRepository.class);
    ReelViewerService svc;
    PostByIdEntity post;

    static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(value);
        return p;
    }

    @BeforeEach
    void setUp() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenReturn(mock(ValueOperations.class));
        svc = new ReelViewerService(engine, meta, new ReelViewerProperties(), mock(CassandraReactionService.class), saves,
                mock(CassandraShareService.class), mock(CassandraCommentService.class), posts, mock(CommentOrdering.class),
                mock(CommentByPostRepository.class), mock(CommentLookupRepository.class), counters, mock(PostHydrator.class),
                mock(FeedSignals.class), mock(ObjectProvider.class), provider(mock(MessageService.class)), mock(RateLimiter.class),
                redis, new ObjectMapper().registerModule(new JavaTimeModule()), mock(NamedParameterJdbcTemplate.class));
        svc.setExtras(provider(collections), provider(stories), provider(sharePage));
        when(counters.findByPostId(any())).thenReturn(Optional.empty());
        post = new PostByIdEntity();
        post.setId(reel); post.setAuthorId(creator); post.setPostType("REEL"); post.setStatus("PUBLISHED");
        post.setVisibility("FOLLOWERS_ONLY"); post.setThumbnailUrl("https://cdn/poster.jpg");
        when(posts.getById(reel)).thenReturn(post);
        ReelCard c = new ReelCard(reel, new Creator(creator, "C", null, false), new Video(null, null, 0, null),
                List.of(), null, "t", new Counts(0, 0, 0), false, false, null, List.of(), Instant.now());
        when(engine.single(any(), eq(reel))).thenReturn(Optional.of(c));
        when(meta.one(reel)).thenReturn(Optional.empty());
        StoryByAuthorEntity story = new StoryByAuthorEntity();
        story.setStoryId(UUID.randomUUID());
        when(stories.createStory(any(), any(), any(), any(), any(), any())).thenReturn(story);
    }

    @Test
    void aPublicReelGoesOnTheSharersStoryAsAPublicPosterCardWithTheLink() {
        when(sharePage.publicPreview(reel)).thenReturn(new ReelSharePageController.Preview(reel, "c", "cap", "p"));
        ShareResult r = svc.share(viewer, reel, new ShareRequest("STORY", null, "look"), null);
        assertThat(r.storyId()).isNotNull();
        verify(stories).createStory(eq(viewer), eq("PHOTO"), eq("PUBLIC"), eq("https://cdn/poster.jpg"), eq("https://cdn/poster.jpg"),
                argThat((String t) -> t.startsWith("look\n") && t.endsWith("/reels/" + reel)));
    }

    @Test
    void someoneElsesNonPublicReelCannotGoOnYourStory() {
        when(sharePage.publicPreview(reel)).thenReturn(null);
        assertThatThrownBy(() -> svc.share(viewer, reel, new ShareRequest("STORY", null, null), null))
                .hasFieldOrPropertyWithValue("errorCode", "SHARE_STORY_NOT_PUBLIC");
        verifyNoInteractions(stories);
    }

    @Test
    void theCreatorMaySharesTheirOwnNonPublicReelWithTheReelsOwnAudience() {
        when(sharePage.publicPreview(reel)).thenReturn(null);
        post.setThumbnailUrl(null);
        svc.share(creator, reel, new ShareRequest("STORY", null, null), null);
        verify(stories).createStory(eq(creator), eq("TEXT"), eq("FOLLOWERS_ONLY"), isNull(), isNull(), anyString());
    }

    @Test
    void puttingASavedReelIntoACollectionMovesItWithoutUnsaving() {
        when(saves.isSaved(reel, viewer)).thenReturn(true);
        svc.save(viewer, reel, true, "Recipes");
        verify(collections).move(viewer, reel, "Recipes");
        verify(saves, never()).toggleSave(any(), any(), any());
    }

    @Test
    void savingIntoANewCollectionRegistersIt() {
        when(saves.isSaved(reel, viewer)).thenReturn(false);
        svc.save(viewer, reel, true, "  Recipes ");
        verify(collections).ensure(viewer, "Recipes");
        verify(saves).toggleSave(reel, viewer, "Recipes");
    }

    @Test
    void creatorPermissionsForDownloadAndRemixAreStoredAndRevokingDownloadDropsCopies() {
        AtomicReference<UUID> revoked = new AtomicReference<>();
        svc.onDownloadRevoked(revoked::set);
        svc.patch(creator, reel, new ReelPatch(null, null, null, new PermissionsPatch(null, null, true, false), null));
        verify(meta).updateSettings(eq(reel), eq(creator), isNull(), isNull(), isNull(), isNull(), eq(true), eq(false), isNull());
        assertThat(revoked.get()).isEqualTo(reel);
    }

    // ── translation ───────────────────────────────────────────────────

    @Test
    void translationAnswers501UntilAProviderIsConfigured() {
        ReelTranslationService t = new ReelTranslationService(engine, mock(PostByIdRepository.class),
                new TranslationProviders(new TranslationProperties(), new ObjectMapper()), new TranslationProperties(),
                mock(RateLimiter.class), mock(NamedParameterJdbcTemplate.class));
        assertThatThrownBy(() -> t.translate(viewer, reel, "en")).hasFieldOrPropertyWithValue("errorCode", "TRANSLATION_UNAVAILABLE");
    }

    ReelTranslationService translator(TranslationProvider provider, NamedParameterJdbcTemplate jdbc) {
        TranslationProviders ps = mock(TranslationProviders.class);
        when(ps.active()).thenReturn(Optional.of(provider));
        PostByIdRepository repo = mock(PostByIdRepository.class);
        PostByIdEntity p = new PostByIdEntity();
        p.setId(reel); p.setTextContent("مرحبا بالعالم");
        when(repo.findById(reel)).thenReturn(Optional.of(p));
        return new ReelTranslationService(engine, repo, ps, new TranslationProperties(), mock(RateLimiter.class), jdbc);
    }

    @Test
    void translationIsCachedPerCaptionAndTargetAndNeverCallsTheProviderTwice() {
        TranslationProvider provider = mock(TranslationProvider.class);
        when(provider.supports(anyString())).thenReturn(true);
        when(provider.name()).thenReturn("google");
        when(provider.translate(anyString(), eq("en"))).thenReturn(new TranslationProvider.Translation("Hello world", "ar"));
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        when(jdbc.query(anyString(), any(MapSqlParameterSource.class), any(RowMapper.class))).thenReturn(List.of());
        var first = translator(provider, jdbc).translate(viewer, reel, "EN");
        assertThat(first.text()).isEqualTo("Hello world");
        assertThat(first.cached()).isFalse();
        verify(jdbc).update(contains("INSERT INTO reel_translations"), any(MapSqlParameterSource.class));

        when(jdbc.query(anyString(), any(MapSqlParameterSource.class), any(RowMapper.class)))
                .thenReturn(List.of(new ReelTranslationService.Result("Hello world", "ar", null, "google", true)));
        var second = translator(provider, jdbc).translate(viewer, reel, "en");
        assertThat(second.cached()).isTrue();
        verify(provider, times(1)).translate(anyString(), anyString());
    }

    @Test
    void unsupportedTargetsAndProviderFailuresGetStableCodes() {
        TranslationProvider provider = mock(TranslationProvider.class);
        when(provider.supports("en")).thenReturn(true);
        when(provider.supports("kmr")).thenReturn(false);
        when(provider.name()).thenReturn("deepl");
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        when(jdbc.query(anyString(), any(MapSqlParameterSource.class), any(RowMapper.class))).thenReturn(List.of());
        assertThatThrownBy(() -> translator(provider, jdbc).translate(viewer, reel, "kmr"))
                .hasFieldOrPropertyWithValue("errorCode", "TRANSLATION_LANGUAGE_UNSUPPORTED");
        assertThatThrownBy(() -> translator(provider, jdbc).translate(viewer, reel, "fr"))
                .hasFieldOrPropertyWithValue("errorCode", "TRANSLATION_LANGUAGE_UNSUPPORTED");
        when(provider.translate(anyString(), eq("en"))).thenThrow(new TranslationException("TRANSLATION_FAILED", "x", true));
        assertThatThrownBy(() -> translator(provider, jdbc).translate(viewer, reel, "en"))
                .hasFieldOrPropertyWithValue("errorCode", "TRANSLATION_FAILED");
    }

    @Test
    void aHiddenReelIsNeverSentToTheProvider() {
        TranslationProvider provider = mock(TranslationProvider.class);
        when(provider.supports(anyString())).thenReturn(true);
        when(engine.single(any(), eq(reel))).thenReturn(Optional.empty());
        assertThatThrownBy(() -> translator(provider, mock(NamedParameterJdbcTemplate.class)).translate(viewer, reel, "en"))
                .hasFieldOrPropertyWithValue("errorCode", "REEL_UNAVAILABLE");
        verify(provider, never()).translate(anyString(), anyString());
    }
}
