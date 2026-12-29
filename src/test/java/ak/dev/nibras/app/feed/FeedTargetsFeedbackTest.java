package ak.dev.nibras.app.feed;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.feed.api.FeedDtos.FeedbackRequest;
import ak.dev.nibras.app.feed.api.FeedDtos.WhySeeingThis;
import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.ranking.FeedSessionService;
import ak.dev.nibras.app.feed.social.EligibilityService;
import ak.dev.nibras.app.feed.social.FeedSignals;
import ak.dev.nibras.app.feed.social.RelationshipService;
import ak.dev.nibras.app.feed.social.SocialContextService;
import ak.dev.nibras.app.feed.store.*;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.service.AuthorAffinityService;
import ak.dev.nibras.app.post.cassandra.service.CassandraReactionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Feedback (hide / not interested / show fewer / more like this) and "Why am I seeing this?" work for research papers and
 * questions as well as posts. Post behaviour is unchanged.
 */
class FeedTargetsFeedbackTest {

    final UUID viewer = UUID.randomUUID();
    final UUID author = UUID.randomUUID();
    final UUID researchId = UUID.randomUUID();
    final UUID postId = UUID.randomUUID();

    FeedTargets targets;
    FeedPreferenceStore prefs;
    TopicScoreStore topics;
    EligibilityService eligibility;
    FeedLogStore logs;
    PostByIdRepository posts;
    FeedActions actions;

    @BeforeEach
    void setUp() {
        targets = mock(FeedTargets.class);
        prefs = mock(FeedPreferenceStore.class);
        topics = mock(TopicScoreStore.class);
        eligibility = mock(EligibilityService.class);
        logs = mock(FeedLogStore.class);
        posts = mock(PostByIdRepository.class);
        RelationshipService relationships = mock(RelationshipService.class);
        when(relationships.graphOf(any())).thenReturn(new RelationshipService.Graph(viewer, Set.of(), Set.of()));
        when(eligibility.filterFor(any())).thenReturn(new EligibilityService.ViewerFilter(viewer, Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of()));
        when(prefs.addFeedback(any())).thenReturn(UUID.randomUUID());
        when(logs.latestFor(any(), any())).thenReturn(Optional.empty());
        actions = new FeedActions(new FeedProperties(), logs, mock(FeedSessionService.class), prefs, topics, mock(AuthorAffinityService.class),
                posts, eligibility, relationships, mock(SocialContextService.class), mock(SocialActivityStore.class), mock(ReactionTypeStore.class),
                mock(CassandraReactionService.class), mock(FeedSignals.class), mock(ProfileLookup.class), targets);
    }

    private FeedTargets.Target research(boolean published) {
        return new FeedTargets.Target(researchId, FeedTargets.Type.RESEARCH, author, 7, published, "PUBLIC", false, Instant.now(), null);
    }

    @Test void hideAResearchPaperIsStoredAndTypedAndTeachesTheTopic() {
        when(targets.require(eq(researchId), isNull())).thenReturn(research(true));
        Map<String, Object> r = actions.feedback(viewer, new FeedbackRequest(researchId.toString(), "NOT_INTERESTED", "TOPIC", null, "RESEARCH"));
        assertThat(r).containsEntry("contentType", "RESEARCH").containsEntry("scope", "TOPIC");
        ArgumentCaptor<FeedPreferenceStore.Feedback> f = ArgumentCaptor.forClass(FeedPreferenceStore.Feedback.class);
        verify(prefs).addFeedback(f.capture());
        assertThat(f.getValue().postId()).isEqualTo(researchId);
        assertThat(f.getValue().topicId()).isEqualTo(7);
        verify(prefs).setContentType(any(), eq("RESEARCH"));
        verify(topics).bump(eq(viewer), eq(7), anyDouble(), anyDouble());
    }

    @Test void explicitContentTypeIsHonouredAndValidated() {
        when(targets.require(eq(researchId), eq(FeedTargets.Type.QUESTION))).thenReturn(
                new FeedTargets.Target(researchId, FeedTargets.Type.QUESTION, author, null, true, "PUBLIC", false, Instant.now(), null));
        actions.feedback(viewer, new FeedbackRequest(researchId.toString(), "HIDE", "POST", null, "QUESTIONS", "QUESTION"));
        verify(prefs).setContentType(any(), eq("QUESTION"));
        assertThrows(BadRequestException.class, () ->
                actions.feedback(viewer, new FeedbackRequest(researchId.toString(), "HIDE", "POST", null, "x", "VIDEO_GAME")));
        // a TOPIC scope on an item without a topic is refused with a neutral message
        assertThrows(BadRequestException.class, () ->
                actions.feedback(viewer, new FeedbackRequest(researchId.toString(), "NOT_INTERESTED", "TOPIC", null, "x", "QUESTION")));
    }

    @Test void postsBehaveAsBefore() {
        PostByIdEntity p = new PostByIdEntity();
        p.setId(postId); p.setAuthorId(author); p.setTopicId(3); p.setStatus("PUBLISHED"); p.setVisibility("PUBLIC"); p.setCreatedAt(Instant.now());
        when(targets.require(eq(postId), isNull())).thenReturn(new FeedTargets.Target(postId, FeedTargets.Type.POST, author, 3, true, "PUBLIC", false, p.getCreatedAt(), p));
        Map<String, Object> r = actions.feedback(viewer, new FeedbackRequest(postId.toString(), "SHOW_FEWER", "POST", null, "FOR_YOU"));
        assertThat(r).containsEntry("contentType", "POST");
        verify(prefs, never()).setContentType(any(), any());
    }

    @Test void whySeeingThisForAResearchPaper() {
        when(targets.require(eq(researchId), isNull())).thenReturn(research(true));
        when(eligibility.eligiblePosts(any(), anyCollection(), any(), any())).thenReturn(Set.of(researchId));
        WhySeeingThis w = actions.why(viewer, researchId, null);
        assertThat(w.contentType()).isEqualTo("RESEARCH");
        assertThat(w.postId()).isEqualTo(researchId.toString());
        assertThat(w.reasons()).isNotEmpty();
        assertThat(w.controls()).anySatisfy(c -> assertThat(c.params()).containsEntry("contentType", "RESEARCH"));
        assertThat(w.controls()).anySatisfy(c -> assertThat(c.params()).containsEntry("topicId", 7));
        // eligibility was asked about a RESEARCH item, not a post
        ArgumentCaptor<Collection<EligibilityService.PostFacts>> facts = ArgumentCaptor.forClass(Collection.class);
        verify(eligibility).eligiblePosts(any(), facts.capture(), any(), any());
        assertThat(facts.getValue()).singleElement().extracting(EligibilityService.PostFacts::entityType).isEqualTo("RESEARCH");
    }

    @Test void whyNeverRevealsAnUnpublishedOrHiddenItem() {
        when(targets.require(eq(researchId), isNull())).thenReturn(research(false));
        when(eligibility.eligiblePosts(any(), anyCollection(), any(), any())).thenReturn(Set.of());
        assertThrows(ResourceNotFoundException.class, () -> actions.why(viewer, researchId, null));
    }

    @Test void typeParsing() {
        assertThat(FeedTargets.parse(null)).isNull();
        assertThat(FeedTargets.parse("research")).isEqualTo(FeedTargets.Type.RESEARCH);
        assertThat(FeedTargets.parse("PUBLICATION")).isEqualTo(FeedTargets.Type.RESEARCH);
        assertThat(FeedTargets.parse("question")).isEqualTo(FeedTargets.Type.QUESTION);
        assertThat(FeedTargets.parse("REEL")).isEqualTo(FeedTargets.Type.POST);
        assertThrows(BadRequestException.class, () -> FeedTargets.parse("nope"));
    }

    @Test void detectionOrderPostThenResearchThenQuestion() {
        PostByIdRepository repo = mock(PostByIdRepository.class);
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        when(repo.findById(any())).thenReturn(Optional.empty());
        when(jdbc.query(anyString(), any(org.springframework.jdbc.core.namedparam.SqlParameterSource.class), any(org.springframework.jdbc.core.RowMapper.class)))
                .thenReturn(List.of());
        FeedTargets t = new FeedTargets(repo, jdbc);
        assertThat(t.find(UUID.randomUUID(), null)).isEmpty();
        verify(jdbc, times(2)).query(anyString(), any(org.springframework.jdbc.core.namedparam.SqlParameterSource.class), any(org.springframework.jdbc.core.RowMapper.class));
        assertThrows(ResourceNotFoundException.class, () -> t.require(UUID.randomUUID(), FeedTargets.Type.POST));
        verify(jdbc, times(2)).query(anyString(), any(org.springframework.jdbc.core.namedparam.SqlParameterSource.class), any(org.springframework.jdbc.core.RowMapper.class));
    }
}
