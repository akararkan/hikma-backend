package ak.dev.nibras.app.moderation.safety;

import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryLookupEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryLookupRepository;
import ak.dev.nibras.app.user.entity.UserProfile;
import ak.dev.nibras.app.user.repository.UserProfileRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class ReportedMediaRescannerTest {

    SafetyIntake intake;
    PostByIdRepository posts;
    StoryLookupRepository storyLookup;
    StoryByAuthorRepository stories;
    UserProfileRepository profiles;
    ReportedMediaRescanner rescanner;
    SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final UUID a1 = UUID.randomUUID(), a2 = UUID.randomUUID(), a3 = UUID.randomUUID(), target = UUID.randomUUID();

    @BeforeEach
    void wire() {
        intake = mock(SafetyIntake.class);
        posts = mock(PostByIdRepository.class);
        storyLookup = mock(StoryLookupRepository.class);
        stories = mock(StoryByAuthorRepository.class);
        profiles = mock(UserProfileRepository.class);
        rescanner = new ReportedMediaRescanner(intake, posts, storyLookup, stories, profiles, meters);
        when(intake.recheck(any(), anyBoolean())).thenReturn(true);
    }

    @Test
    void aPostMapsToItsMediaIdsAndToAssetsFoundInItsUrls() {
        when(posts.findById(target)).thenReturn(Optional.of(PostByIdEntity.builder().id(target)
                .mediaIds(List.of(a1.toString(), "not-a-uuid", ""))
                .mediaUrls(List.of("/api/v1/media/media/" + a1 + "/x.webp", "/api/v1/media/media/" + a2 + "/y.webp", "https://other.example/z.jpg")).build()));
        assertEquals(List.of(a1, a2), rescanner.assetsOf("POST", target), "de-duplicated, order-preserving, junk ignored");
        assertEquals(2, rescanner.onReport("POST", target));
        verify(intake).recheck(a1, true);
        verify(intake).recheck(a2, true);
        assertEquals(2.0, meters.counter("safety.report_rescan", "target", "post").count());
    }

    @Test
    void aStoryMapsToItsAssetThroughTheLookupTable() {
        UUID author = UUID.randomUUID();
        when(storyLookup.findById(target)).thenReturn(Optional.of(StoryLookupEntity.builder().storyId(target).authorId(author).build()));
        StoryByAuthorEntity mine = StoryByAuthorEntity.builder().authorId(author).storyId(target).mediaAssetId(a1.toString()).build();
        StoryByAuthorEntity other = StoryByAuthorEntity.builder().authorId(author).storyId(UUID.randomUUID()).mediaAssetId(a2.toString()).build();
        when(stories.activeStories(author)).thenReturn(List.of(other, mine));
        assertEquals(List.of(a1), rescanner.assetsOf("STORY", target));
    }

    @Test
    void aUserMapsToAvatarAndCover() {
        UserProfile p = new UserProfile();
        p.setAvatarMediaId(a1);
        p.setCoverMediaId(a3);
        when(profiles.findByUserId(target)).thenReturn(Optional.of(p));
        assertEquals(List.of(a1, a3), rescanner.assetsOf("USER", target));
    }

    @Test
    void textOnlyTargetsHaveNothingToRescan() {
        for (String t : new String[]{"COMMENT", "MESSAGE", "ANSWER", "QUESTION", "RESEARCH"}) {
            assertEquals(List.of(), rescanner.assetsOf(t, target), t);
            assertEquals(0, rescanner.onReport(t, target));
        }
        verifyNoInteractions(intake);
    }

    @Test
    void aFailureOnOneAssetDoesNotStopTheOthersOrFailTheReport() {
        when(posts.findById(target)).thenReturn(Optional.of(PostByIdEntity.builder().id(target).mediaIds(List.of(a1.toString(), a2.toString())).build()));
        when(intake.recheck(eq(a1), anyBoolean())).thenThrow(new IllegalStateException("queue down"));
        assertEquals(1, rescanner.onReport("POST", target));
        when(posts.findById(target)).thenThrow(new IllegalStateException("cassandra down"));
        assertDoesNotThrow(() -> rescanner.onReport("POST", target));
    }

    @Test
    void whenTheLayerIsOffNothingIsQueued() {
        when(intake.recheck(any(), anyBoolean())).thenReturn(false);
        when(posts.findById(target)).thenReturn(Optional.of(PostByIdEntity.builder().id(target).mediaIds(List.of(a1.toString())).build()));
        assertEquals(0, rescanner.onReport("POST", target));
    }
}
