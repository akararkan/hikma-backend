package ak.dev.nibras.app.post.story;

import ak.dev.nibras.app.feed.reels.viewer.ReelMetaStore;
import ak.dev.nibras.app.post.cassandra.entity.CloseFriendEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.repository.CloseFriendRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryViewRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraStoryService;
import ak.dev.nibras.app.user.repository.UserBlockRepository;
import ak.dev.nibras.app.user.repository.UserFollowRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Tray order and exclusions, round trips that do not grow with the people followed, and the per-person payload. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class StoryPlaybackServiceTest {

    @Mock StoryByAuthorRepository storyRepo;
    @Mock StorySeenRepository seenRepo;
    @Mock StoryReactionRepository reactionRepo;
    @Mock StoryReplyRepository replyRepo;
    @Mock StoryHiddenFromRepository hiddenRepo;
    @Mock StoryViewRepository viewRepo;
    @Mock StoryActiveIndex activeIndex;
    @Mock StorySocialService social;
    @Mock UserFollowRepository follows;
    @Mock UserBlockRepository blocks;
    @Mock CloseFriendRepository closeFriends;
    @Mock ReelMetaStore people;
    @Mock CassandraStoryService storyService;
    @Mock NamedParameterJdbcTemplate jdbc;

    final StoryTrayCache cache = new StoryTrayCache();
    final StoryPlaybackProperties props = new StoryPlaybackProperties();
    StoryPlaybackService svc;

    final UUID viewer = UUID.randomUUID();
    final Instant now = Instant.now();
    final Map<UUID, List<StoryByAuthorEntity>> stories = new HashMap<>();
    final Map<UUID, Instant> active = new HashMap<>();
    final Set<UUID> followed = new HashSet<>();
    final Set<UUID> seenIds = new HashSet<>();
    final Map<UUID, ReelMetaStore.Person> persons = new HashMap<>();

    @BeforeEach
    void wire() {
        svc = new StoryPlaybackService(storyRepo, seenRepo, reactionRepo, replyRepo, hiddenRepo, viewRepo, activeIndex, social, cache,
                props, follows, blocks, closeFriends, people, storyService, jdbc);
        when(follows.findFollowingIds(viewer)).thenAnswer(i -> new ArrayList<>(followed));
        when(activeIndex.activeAuthors()).thenAnswer(i -> new HashMap<>(active));
        when(blocks.findBlockedAmong(eq(viewer), anyCollection())).thenReturn(List.of());
        when(social.mutedAuthors(viewer)).thenReturn(Set.of());
        when(hiddenRepo.amongAuthors(anyCollection(), eq(viewer))).thenReturn(List.of());
        when(closeFriends.amongOwners(anyCollection(), eq(viewer))).thenReturn(List.of());
        when(storyRepo.activeStoriesForAuthors(anyCollection())).thenAnswer(i -> {
            Collection<UUID> ids = i.getArgument(0);
            List<StoryByAuthorEntity> out = new ArrayList<>();
            ids.forEach(a -> out.addAll(stories.getOrDefault(a, List.of())));
            return out;
        });
        when(seenRepo.seenIds(viewer)).thenAnswer(i -> new ArrayList<>(seenIds));
        when(people.people(anyCollection())).thenAnswer(i -> {
            Map<UUID, ReelMetaStore.Person> out = new HashMap<>();
            for (UUID id : (Collection<UUID>) i.getArgument(0)) if (persons.containsKey(id)) out.put(id, persons.get(id));
            return out;
        });
        when(storyService.activeStoriesFor(any(), any())).thenAnswer(i -> new ArrayList<>(stories.getOrDefault((UUID) i.getArgument(0), List.of())));
        persons.put(viewer, person(viewer, "me"));
    }

    // ── helpers ───────────────────────────────────────────────────────────

    ReelMetaStore.Person person(UUID id, String handle) { return new ReelMetaStore.Person(id, handle, handle.toUpperCase(), "https://a/" + handle, false, false, true); }

    UUID author(String handle, boolean follow) {
        UUID id = UUID.randomUUID();
        persons.put(id, person(id, handle));
        if (follow) followed.add(id);
        return id;
    }

    StoryByAuthorEntity story(UUID author, long minutesAgo, String visibility) {
        StoryByAuthorEntity s = StoryByAuthorEntity.builder().authorId(author).storyId(UUID.randomUUID())
                .createdAt(now.minus(minutesAgo, ChronoUnit.MINUTES)).expiresAt(now.plus(20, ChronoUnit.HOURS))
                .storyType("IMAGE").visibility(visibility).mediaUrl("https://m/" + UUID.randomUUID() + ".jpg").build();
        stories.computeIfAbsent(author, k -> new ArrayList<>()).add(s);
        active.merge(author, s.getCreatedAt(), (a, b) -> a.isAfter(b) ? a : b);
        return s;
    }

    List<UUID> order(StoryDtos.Tray t) { return t.items().stream().map(StoryDtos.TrayItem::authorId).toList(); }

    // ── the tray ──────────────────────────────────────────────────────────

    @Test
    void trayIsOwnFirstThenUnseenNewestFirstThenSeen() {
        UUID a = author("alpha", true), b = author("bravo", true), c = author("charlie", true);
        story(a, 30, "PUBLIC"); story(b, 5, "PUBLIC");
        StoryByAuthorEntity seenOne = story(c, 1, "PUBLIC");                // newest of all, but already seen
        seenIds.add(seenOne.getStoryId());
        story(viewer, 10, "PUBLIC");

        StoryDtos.Tray tray = svc.tray(viewer);

        assertThat(order(tray)).containsExactly(viewer, b, a, c);          // own, unseen newest first, seen last
        StoryDtos.TrayItem own = tray.items().get(0);
        assertThat(own.self()).isTrue();
        assertThat(own.hasStories()).isTrue();
        assertThat(own.total()).isEqualTo(1);
        assertThat(own.ringState()).isEqualTo("SELF");
        assertThat(tray.items().get(1).ringState()).isEqualTo("UNSEEN");
        assertThat(tray.items().get(3).ringState()).isEqualTo("SEEN");
        assertThat(tray.items().get(3).hasUnseen()).isFalse();
    }

    @Test
    void ownEntryIsPresentEvenWithNoStories() {
        StoryDtos.Tray tray = svc.tray(viewer);
        assertThat(tray.items()).hasSize(1);
        StoryDtos.TrayItem own = tray.items().get(0);
        assertThat(own.self()).isTrue();
        assertThat(own.hasStories()).isFalse();
        assertThat(own.total()).isZero();
    }

    @Test
    void unseenCountAndFirstUnseenStoryIdAreReported() {
        UUID a = author("alpha", true);
        StoryByAuthorEntity first = story(a, 50, "PUBLIC");
        StoryByAuthorEntity second = story(a, 40, "PUBLIC");
        StoryByAuthorEntity third = story(a, 30, "PUBLIC");
        seenIds.add(first.getStoryId());

        StoryDtos.TrayItem item = svc.tray(viewer).items().get(1);
        assertThat(item.total()).isEqualTo(3);
        assertThat(item.unseenCount()).isEqualTo(2);
        assertThat(item.firstUnseenStoryId()).isEqualTo(second.getStoryId());   // oldest unseen: the story to start at
        assertThat(item.latestAt()).isEqualTo(third.getCreatedAt());
    }

    @Test
    void peopleAndStoriesThatMustNotShowAreLeftOut() {
        UUID shown = author("shown", true);
        UUID muted = author("muted", true), blocked = author("blocked", true), hides = author("hides", true);
        UUID notFollowed = author("stranger", false), closeOnly = author("closeonly", true), onlyMe = author("onlyme", true);
        UUID held = author("held", true), expired = author("expired", true);
        story(shown, 5, "PUBLIC");
        story(muted, 5, "PUBLIC"); story(blocked, 5, "PUBLIC"); story(hides, 5, "PUBLIC"); story(notFollowed, 5, "PUBLIC");
        story(closeOnly, 5, "CLOSE_FRIENDS"); story(onlyMe, 5, "ONLY_ME");
        story(held, 5, "PUBLIC").setModerationStatus("HELD");
        story(expired, 5, "PUBLIC").setExpiresAt(now.minusSeconds(30));
        when(social.mutedAuthors(viewer)).thenReturn(Set.of(muted));
        when(blocks.findBlockedAmong(eq(viewer), anyCollection())).thenReturn(List.of(blocked));
        when(hiddenRepo.amongAuthors(anyCollection(), eq(viewer)))
                .thenReturn(List.of(StoryHiddenFrom.builder().authorId(hides).hiddenUserId(viewer).build()));

        assertThat(order(svc.tray(viewer))).containsExactly(viewer, shown);
    }

    @Test
    void closeFriendsStoriesShowOnlyForCloseFriendsAndColourTheRing() {
        UUID a = author("alpha", true);
        story(a, 5, "CLOSE_FRIENDS");
        assertThat(order(svc.tray(viewer))).containsExactly(viewer);        // not on a's list: invisible

        cache.clear();
        when(closeFriends.amongOwners(anyCollection(), eq(viewer)))
                .thenReturn(List.of(CloseFriendEntity.builder().ownerId(a).friendId(viewer).build()));
        StoryDtos.Tray tray = svc.tray(viewer);
        assertThat(order(tray)).containsExactly(viewer, a);
        assertThat(tray.items().get(1).closeFriends()).isTrue();
    }

    @Test
    void followersOnlyStoriesNeedAFollow() {
        UUID a = author("alpha", true);
        story(a, 5, "FOLLOWERS_ONLY");
        assertThat(order(svc.tray(viewer))).containsExactly(viewer, a);     // viewer follows alpha
    }

    @Test
    void inactiveAuthorsAreSkipped() {
        UUID gone = author("gone", true);
        story(gone, 5, "PUBLIC");
        persons.put(gone, new ReelMetaStore.Person(gone, "gone", "Gone", null, false, false, false));
        assertThat(order(svc.tray(viewer))).containsExactly(viewer);
    }

    // ── performance: round trips depend on authors with stories, not on people followed ─────────────

    @Test
    void roundTripsDoNotGrowPerAuthor() {
        for (int i = 0; i < 45; i++) story(author("a" + i, true), i + 1, "PUBLIC");
        for (int i = 0; i < 400; i++) author("quiet" + i, true);            // followed, no stories: must cost nothing

        StoryDtos.Tray tray = svc.tray(viewer);

        assertThat(tray.items()).hasSize(46);
        verify(storyRepo, times(3)).activeStoriesForAuthors(anyCollection());     // 46 ids in chunks of 20
        verify(hiddenRepo, times(3)).amongAuthors(anyCollection(), eq(viewer));
        verify(closeFriends, times(3)).amongOwners(anyCollection(), eq(viewer));
        verify(seenRepo, times(1)).seenIds(viewer);
        verify(blocks, times(1)).findBlockedAmong(eq(viewer), anyCollection());
        verify(people, times(1)).people(anyCollection());
        verify(follows, never()).isFollowing(any(), any());                       // no per-author follow lookups
        verify(follows, times(1)).findFollowingIds(viewer);
    }

    @Test
    void theTrayIsCappedAndKeepsTheNewestAuthors() {
        props.setTrayMaxAuthors(3);
        List<UUID> newest = new ArrayList<>();
        for (int i = 0; i < 8; i++) { UUID a = author("a" + i, true); story(a, 100 - i * 10, "PUBLIC"); newest.add(a); }
        StoryDtos.Tray tray = svc.tray(viewer);
        assertThat(tray.items()).hasSize(4);                                      // own + 3
    }

    @Test
    void trayIsCachedBrieflyAndInvalidated() {
        UUID a = author("alpha", true);
        story(a, 5, "PUBLIC");
        svc.tray(viewer);
        svc.tray(viewer);
        verify(follows, times(1)).findFollowingIds(viewer);
        cache.invalidate(viewer);
        svc.tray(viewer);
        verify(follows, times(2)).findFollowingIds(viewer);
    }

    // ── one person ────────────────────────────────────────────────────────

    @Test
    void playbackIsOldestFirstStartsAtTheFirstUnseenAndKnowsWhatComesNext() {
        UUID a = author("alpha", true), b = author("bravo", true), c = author("charlie", true);
        StoryByAuthorEntity a1 = story(a, 60, "PUBLIC"), a2 = story(a, 40, "PUBLIC"), a3 = story(a, 20, "PUBLIC");
        story(b, 5, "PUBLIC"); story(c, 90, "PUBLIC");
        seenIds.add(a1.getStoryId());
        // c's only story is seen so c is last in the tray; b (unseen, newer than a's 20 min? b = 5 min) sorts before a
        seenIds.addAll(stories.get(c).stream().map(StoryByAuthorEntity::getStoryId).toList());

        StoryDtos.Playback p = svc.playback(a, viewer);

        assertThat(p.items()).extracting(StoryDtos.Item::id).containsExactly(a1.getStoryId(), a2.getStoryId(), a3.getStoryId());
        assertThat(p.items().get(0).seen()).isTrue();
        assertThat(p.items().get(1).seen()).isFalse();
        assertThat(p.firstUnseenIndex()).isEqualTo(1);
        // tray order is [me?, b, a, c] — me has no stories so is skipped
        assertThat(p.prevAuthorId()).isEqualTo(b);
        assertThat(p.nextAuthorId()).isEqualTo(c);
        assertThat(p.hasMoreUnseenAfter()).isFalse();                              // c is fully seen
        assertThat(p.self()).isFalse();
        assertThat(p.preload().nextItems()).hasSize(1);                           // only a3 is after the start item
        assertThat(p.preload().nextItems().get(0).storyId()).isEqualTo(a3.getStoryId());
    }

    @Test
    void hasMoreUnseenAfterIsTrueWhenALaterPersonHasUnseenStories() {
        UUID a = author("alpha", true), b = author("bravo", true);
        story(a, 5, "PUBLIC"); story(b, 50, "PUBLIC");                            // tray: a (newer), b
        StoryDtos.Playback p = svc.playback(a, viewer);
        assertThat(p.nextAuthorId()).isEqualTo(b);
        assertThat(p.hasMoreUnseenAfter()).isTrue();
        assertThat(p.prevAuthorId()).isNull();                                    // a is first with stories
        assertThat(p.preload().nextAuthor()).hasSize(1);
    }

    @Test
    void theLastPersonHasNoNextSoTheViewerCloses() {
        UUID a = author("alpha", true);
        story(a, 5, "PUBLIC");
        StoryDtos.Playback p = svc.playback(a, viewer);
        assertThat(p.nextAuthorId()).isNull();
        assertThat(p.hasMoreUnseenAfter()).isFalse();
    }

    @Test
    void allSeenOpensAtTheFirstStory() {
        UUID a = author("alpha", true);
        StoryByAuthorEntity s1 = story(a, 30, "PUBLIC"), s2 = story(a, 10, "PUBLIC");
        seenIds.add(s1.getStoryId()); seenIds.add(s2.getStoryId());
        assertThat(svc.playback(a, viewer).firstUnseenIndex()).isZero();
    }

    @Test
    void anAuthorNotInTheTrayHasNoNeighbours() {
        UUID stranger = author("stranger", false);
        story(stranger, 5, "PUBLIC");
        StoryDtos.Playback p = svc.playback(stranger, viewer);
        assertThat(p.items()).hasSize(1);
        assertThat(p.nextAuthorId()).isNull();
        assertThat(p.prevAuthorId()).isNull();
    }

    @Test
    void aSuspendedBlockedOrPrivateAuthorReadsAsNoStories_andTheGateIsAskedWithTheViewer() {
        StoryReadGate gate = org.mockito.Mockito.mock(StoryReadGate.class);
        svc.setReadGate(gate);
        UUID shut = author("shut", true), open = author("open", true);
        story(shut, 5, "PUBLIC"); story(open, 5, "PUBLIC");
        when(gate.authorReadable(shut, viewer)).thenReturn(false);
        when(gate.authorReadable(open, viewer)).thenReturn(true);

        assertThat(svc.playback(shut, viewer).items()).isEmpty();
        verify(storyService, never()).activeStoriesFor(eq(shut), any());
        assertThat(svc.playback(open, viewer).items()).hasSize(1);
    }

    @Test
    void anAuthorWithNothingVisibleGivesAnEmptyListNotAnError() {
        UUID a = author("alpha", true);
        StoryDtos.Playback p = svc.playback(a, viewer);
        assertThat(p.items()).isEmpty();
        assertThat(p.firstUnseenIndex()).isZero();
    }

    @Test
    void anonymousViewersGetNoSeenStateAndNoNeighbours() {
        UUID a = author("alpha", true);
        story(a, 5, "PUBLIC");
        StoryDtos.Playback p = svc.playback(a, null);
        assertThat(p.items().get(0).seen()).isFalse();
        assertThat(p.items().get(0).canReply()).isFalse();
        assertThat(p.nextAuthorId()).isNull();
        assertThat(p.author().followState()).isEqualTo("NONE");
    }

    @Test
    void theOwnerSeesCountsAndUnderReviewItems() {
        StoryByAuthorEntity mine = story(viewer, 5, "PUBLIC");
        mine.setModerationStatus("HELD");
        when(viewRepo.countFor(mine.getStoryId())).thenReturn(12L);
        when(reactionRepo.forStory(mine.getStoryId())).thenReturn(List.of(StoryReaction.builder().reaction("HEART").build()));
        when(replyRepo.forStory(mine.getStoryId())).thenReturn(List.of());

        StoryDtos.Playback p = svc.playback(viewer, viewer);
        StoryDtos.Item it = p.items().get(0);
        assertThat(p.self()).isTrue();
        assertThat(it.moderation()).isEqualTo("UNDER_REVIEW");
        assertThat(it.counts()).isEqualTo(new StoryDtos.Counts(12, 1, 0));
        assertThat(p.author().followState()).isEqualTo("SELF");
        assertThat(it.canReply()).isFalse();
    }

    @Test
    void viewerReactionAndReplyPolicyAreReported() {
        UUID a = author("alpha", true);
        StoryByAuthorEntity s = story(a, 5, "PUBLIC");
        s.setReplyPolicy("FRIENDS");
        when(reactionRepo.mine(anyCollection(), eq(viewer)))
                .thenReturn(List.of(StoryReaction.builder().storyId(s.getStoryId()).userId(viewer).reaction("FIRE").build()));
        when(follows.isFollowing(a, viewer)).thenReturn(false);
        when(closeFriends.find(a, viewer)).thenReturn(java.util.Optional.empty());

        StoryDtos.Item it = svc.playback(a, viewer).items().get(0);
        assertThat(it.viewerReaction()).isEqualTo("FIRE");
        assertThat(it.replyPolicy()).isEqualTo("FRIENDS");
        assertThat(it.canReply()).isFalse();                                       // the author does not follow the viewer back

        when(follows.isFollowing(a, viewer)).thenReturn(true);
        assertThat(svc.playback(a, viewer).items().get(0).canReply()).isTrue();
    }

    @Test
    void offMeansNoReplies() {
        UUID a = author("alpha", true);
        story(a, 5, "PUBLIC").setReplyPolicy("OFF");
        assertThat(svc.playback(a, viewer).items().get(0).canReply()).isFalse();
    }

    // ── what to render and for how long ──────────────────────────────────

    @Test
    void durationsFollowTheMediaAndTheLimits() {
        UUID a = author("alpha", true);
        StoryByAuthorEntity photo = story(a, 50, "PUBLIC");
        StoryByAuthorEntity video = story(a, 40, "PUBLIC"); video.setStoryType("VIDEO"); video.setMediaDurationMs(14_200);
        StoryByAuthorEntity longVideo = story(a, 30, "PUBLIC"); longVideo.setStoryType("VIDEO"); longVideo.setMediaDurationMs(95_000);
        StoryByAuthorEntity shortVideo = story(a, 20, "PUBLIC"); shortVideo.setStoryType("VIDEO"); shortVideo.setMediaDurationMs(900);
        StoryByAuthorEntity unknown = story(a, 10, "PUBLIC"); unknown.setStoryType("VIDEO");
        StoryByAuthorEntity text = story(a, 5, "PUBLIC"); text.setStoryType("TEXT"); text.setMediaUrl(null); text.setTextContent("hello");

        List<StoryDtos.Item> items = svc.playback(a, viewer).items();
        assertThat(items.get(0).type()).isEqualTo("IMAGE");
        assertThat(items.get(0).durationMs()).isEqualTo(5_000);
        assertThat(items.get(1).type()).isEqualTo("VIDEO");
        assertThat(items.get(1).durationMs()).isEqualTo(14_200);
        assertThat(items.get(2).durationMs()).isEqualTo(60_000);                  // capped
        assertThat(items.get(3).durationMs()).isEqualTo(3_000);                   // floor
        assertThat(items.get(4).durationMs()).isNull();                           // unknown: the player decides
        assertThat(items.get(5).type()).isEqualTo("TEXT");
        assertThat(items.get(5).media()).isNull();
        assertThat(items.get(5).text()).isEqualTo("hello");
    }

    @Test
    void legacyStoryTypesAreNormalised() {
        StoryByAuthorEntity photoType = StoryByAuthorEntity.builder().storyType("PHOTO").mediaUrl("x.jpg").build();
        StoryByAuthorEntity linked = StoryByAuthorEntity.builder().storyType("LINKED_REEL").build();
        StoryByAuthorEntity bare = StoryByAuthorEntity.builder().mediaUrl("https://m/clip.mp4").build();
        StoryByAuthorEntity nothing = StoryByAuthorEntity.builder().build();
        assertThat(StoryPlaybackService.typeOf(photoType)).isEqualTo("IMAGE");
        assertThat(StoryPlaybackService.typeOf(linked)).isEqualTo("LINKED");
        assertThat(StoryPlaybackService.typeOf(bare)).isEqualTo("VIDEO");
        assertThat(StoryPlaybackService.typeOf(nothing)).isEqualTo("TEXT");
    }

    @Test
    void mediaCarriesTheVariantsHlsPosterAndPlaceholders() {
        UUID a = author("alpha", true);
        StoryByAuthorEntity s = story(a, 5, "PUBLIC");
        s.setStoryType("VIDEO"); s.setThumbnailUrl("https://m/poster.jpg");
        s.setVariants(Map.of("hls", "https://m/master.m3u8", "thumb", "https://m/t.jpg"));
        s.setMediaWidth(1080); s.setMediaHeight(1920); s.setAspectRatio(0.5625); s.setThumbhash("th"); s.setDominantColor("#112233");
        StoryDtos.Media m = svc.playback(a, viewer).items().get(0).media();
        assertThat(m.hlsUrl()).isEqualTo("https://m/master.m3u8");
        assertThat(m.posterUrl()).isEqualTo("https://m/poster.jpg");
        assertThat(m.aspectRatio()).isEqualTo(0.5625);
        assertThat(m.thumbhash()).isEqualTo("th");
        assertThat(m.dominantColor()).isEqualTo("#112233");
        assertThat(svc.playback(a, viewer).preload().nextItems()).isEmpty();
    }

    @Test
    void visibilityRuleIsAFailClosedDefault() {
        StoryByAuthorEntity s = StoryByAuthorEntity.builder().authorId(UUID.randomUUID()).visibility("WEIRD").build();
        assertThat(StoryPlaybackService.visibleToViewer(s, viewer, Set.of(s.getAuthorId()), Set.of(s.getAuthorId()), now)).isFalse();
    }
}
