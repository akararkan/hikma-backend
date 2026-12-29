package ak.dev.nibras.app.suggestions.service;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.post.cassandra.entity.StoryByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.repository.StoryByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.UserAuthorAffinityRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraStoryService;
import ak.dev.nibras.app.suggestions.api.SuggestionDtos;
import ak.dev.nibras.app.suggestions.data.SuggestionQueries;
import ak.dev.nibras.app.suggestions.data.SuggestionQueries.Facts;
import ak.dev.nibras.app.suggestions.rules.SuggestionRules.ReasonKey;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.entity.UserProfile;
import ak.dev.nibras.app.user.repository.UserProfileRepository;
import ak.dev.nibras.app.user.repository.UserRepository;
import ak.dev.nibras.app.user.service.VerifiedLookup;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** The service around the rules: the per-page safety pass, paging over the cached list, rings and settings. */
@SuppressWarnings("unchecked")
class AccountSuggestionServiceTest {

    SuggestionQueries q = mock(SuggestionQueries.class);
    UserRepository users = mock(UserRepository.class);
    UserProfileRepository profiles = mock(UserProfileRepository.class);
    VerifiedLookup verified = mock(VerifiedLookup.class);
    StoryByAuthorRepository stories = mock(StoryByAuthorRepository.class);
    CassandraStoryService storyService = mock(CassandraStoryService.class);
    UserAuthorAffinityRepository affinity = mock(UserAuthorAffinityRepository.class);
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    ValueOperations<String, String> ops = mock(ValueOperations.class);
    AccountSuggestionService svc;

    UUID me = UUID.randomUUID();
    Map<UUID, Facts> facts = new HashMap<>();
    Map<UUID, Long> mutual = new HashMap<>();

    @BeforeEach
    void setUp() {
        svc = new AccountSuggestionService(q, users, profiles, verified, stories, storyService, affinity, redis, mock(RateLimiter.class));
        facts.put(me, f(me, false, false));   // the viewer's own facts (age group): without them nobody is shown
        when(redis.opsForValue()).thenReturn(ops);
        when(verified.verifiedAmong(any())).thenReturn(Set.of());
        when(q.friendsOfFriends(eq(me), anyInt())).thenAnswer(i -> mutual.entrySet().stream()
                .map(e -> new SuggestionQueries.Counted(e.getKey(), e.getValue())).toList());
        when(q.facts(eq(me), any())).thenAnswer(i -> {
            Map<UUID, Facts> out = new HashMap<>();
            for (UUID id : (Collection<UUID>) i.getArgument(1)) if (facts.containsKey(id)) out.put(id, facts.get(id));
            return out;
        });
        when(users.findActiveByIdIn(any())).thenAnswer(i -> ((Collection<UUID>) i.getArgument(0)).stream()
                .filter(facts::containsKey).map(id -> { User u = new User(); u.setId(id); u.setUsername("u" + id.toString().substring(0, 6)); u.setFname("A"); u.setLname("B"); return u; }).toList());
        when(profiles.findAllByUserIdIn(any())).thenReturn(List.of());
    }

    Facts f(UUID id, boolean blocked, boolean isPrivate) {
        return new Facts(id, LocalDateTime.now().minusDays(100), false, false, isPrivate, false, true, false, false, false,
                blocked, false, null, false, 0, 40, 6, 0.05, null);
    }

    Facts aged(UUID id, String ageGroup) {
        Facts b = f(id, false, false);
        return new Facts(b.id(), b.createdAt(), false, false, false, false, true, false, false, false, false, false, null, false,
                0, 40, 6, 0.05, null, ageGroup);
    }

    @Test
    void an_adult_is_never_suggested_to_a_minor_and_a_minor_never_to_an_adult() {
        UUID adult = person(5), minor = person(4), legacy = person(3);
        facts.put(minor, aged(minor, "minor"));
        facts.put(legacy, aged(legacy, null));                       // legacy row: counts as adult
        // viewer is an adult
        assertThat(svc.people(me, 10, null, false).items()).extracting(SuggestionDtos.Account::id).containsExactly(adult, legacy);
        // viewer is a minor
        facts.put(me, aged(me, "minor"));
        assertThat(svc.people(me, 10, null, false).items()).extracting(SuggestionDtos.Account::id).containsExactly(minor);
    }

    @Test
    void popular_and_starter_cards_use_the_same_age_check_and_fail_closed_without_viewer_facts() {
        UUID adult = person(1), minor = person(1);
        facts.put(minor, aged(minor, "minor"));
        assertThat(svc.starterCards(me, List.of(adult, minor), java.util.Set.of())).extracting(SuggestionDtos.Account::id).containsExactly(adult);
        facts.put(me, aged(me, "minor"));
        assertThat(svc.starterCards(me, List.of(adult, minor), java.util.Set.of())).extracting(SuggestionDtos.Account::id).containsExactly(minor);
        facts.remove(me);                                            // cannot read the viewer: show nobody
        assertThat(svc.starterCards(me, List.of(adult, minor), java.util.Set.of())).isEmpty();
        assertThat(svc.people(me, 10, null, false).items()).isEmpty();
    }

    UUID person(long m) { UUID id = UUID.randomUUID(); facts.put(id, f(id, false, false)); mutual.put(id, m); return id; }

    @Test
    void ranks_by_mutuals_with_one_reason_each() {
        UUID a = person(5), b = person(2), c = person(9);
        SuggestionDtos.Page p = svc.people(me, 10, null, false);
        assertThat(p.items()).extracting(SuggestionDtos.Account::id).containsExactly(c, a, b);
        assertThat(p.items().getFirst().reason()).isEqualTo(new SuggestionDtos.Reason("mutual", 9));
        assertThat(p.nextCursor()).isNull();
    }

    @Test
    void a_block_after_caching_takes_effect_on_the_next_page() {
        UUID a = person(5), b = person(4);
        when(ops.get(anyString())).thenReturn(null);
        svc.people(me, 10, null, false);
        // the list is now cached; the candidate blocks the viewer
        when(ops.get(anyString())).thenReturn(AccountSuggestionService.encode(List.of(
                new AccountSuggestionService.Ranked(a, ReasonKey.MUTUAL, 5, false), new AccountSuggestionService.Ranked(b, ReasonKey.MUTUAL, 4, false))));
        facts.put(a, f(a, true, false));
        assertThat(svc.people(me, 10, null, false).items()).extracting(SuggestionDtos.Account::id).containsExactly(b);
    }

    @Test
    void pages_through_the_cached_list_without_gaps_or_repeats() {
        List<AccountSuggestionService.Ranked> cached = new ArrayList<>();
        for (int i = 0; i < 25; i++) { UUID id = person(1); cached.add(new AccountSuggestionService.Ranked(id, ReasonKey.MUTUAL, 1, false)); }
        facts.put(cached.get(3).id(), f(cached.get(3).id(), true, false));   // one became ineligible
        when(ops.get(anyString())).thenReturn(AccountSuggestionService.encode(cached));
        List<UUID> seen = new ArrayList<>();
        String cursor = null;
        do {
            SuggestionDtos.Page p = svc.people(me, 8, cursor, false);
            p.items().forEach(x -> seen.add(x.id()));
            cursor = p.nextCursor();
        } while (cursor != null);
        assertThat(seen).doesNotHaveDuplicates().hasSize(24).doesNotContain(cached.get(3).id());
    }

    @Test
    void the_ring_only_for_a_viewable_story_and_never_for_a_private_account() {
        UUID pub = person(3), priv = person(2), hidden = person(1);
        facts.put(priv, f(priv, false, true));
        StoryByAuthorEntity s1 = story(pub), s2 = story(hidden);
        when(stories.activeStoriesForAuthors(any())).thenReturn(List.of(s1, s2));
        when(storyService.canView(s1, me)).thenReturn(true);
        when(storyService.canView(s2, me)).thenReturn(false);
        Map<UUID, Boolean> ring = new HashMap<>();
        svc.people(me, 10, null, false).items().forEach(a -> ring.put(a.id(), a.hasActiveStory()));
        assertThat(ring).containsEntry(pub, true).containsEntry(priv, false).containsEntry(hidden, false);
        verify(storyService, never()).canView(argThat(s -> s != null && priv.equals(s.getAuthorId())), any());
    }

    @Test
    void an_expired_story_shows_no_ring() {
        UUID a = person(3);
        StoryByAuthorEntity s = story(a);
        s.setExpiresAt(Instant.now().minusSeconds(5));
        when(stories.activeStoriesForAuthors(any())).thenReturn(List.of(s));
        when(storyService.canView(any(), any())).thenReturn(true);
        assertThat(svc.people(me, 10, null, false).items().getFirst().hasActiveStory()).isFalse();
    }

    @Test
    void settings_patch_changes_only_what_is_sent_and_checks_input() {
        when(q.settings(me)).thenReturn(SuggestionQueries.Settings.DEFAULTS);
        SuggestionDtos.Settings s = svc.updateSettings(me, new SuggestionDtos.SettingsPatch(false, null, null, null, null, null, null, "Asia/Baghdad"));
        assertThat(s.suggestMe()).isFalse();
        assertThat(s.followBack()).isTrue();
        assertThat(s.popularPick()).isFalse();
        assertThat(s.quietStartHour()).isEqualTo(22);
        assertThat(s.timeZone()).isEqualTo("Asia/Baghdad");
        assertThatThrownBy(() -> svc.updateSettings(me, new SuggestionDtos.SettingsPatch(null, null, null, null, null, 24, null, null)))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> svc.updateSettings(me, new SuggestionDtos.SettingsPatch(null, null, null, null, null, null, null, "Mars/Base")))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void cursors_are_checked() {
        assertThatThrownBy(() -> AccountSuggestionService.parsePair("not-a-cursor")).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> AccountSuggestionService.parseIndex("x")).isInstanceOf(BadRequestException.class);
        String c = AccountSuggestionService.pair("1200", UUID.randomUUID().toString());
        assertThat(AccountSuggestionService.parsePair(c)[0]).isEqualTo("1200");
    }

    @Test
    void the_cache_format_round_trips() {
        List<AccountSuggestionService.Ranked> r = List.of(new AccountSuggestionService.Ranked(UUID.randomUUID(), ReasonKey.MUTUAL, 7, false),
                new AccountSuggestionService.Ranked(UUID.randomUUID(), ReasonKey.POPULAR, null, true));
        assertThat(AccountSuggestionService.decode(AccountSuggestionService.encode(r))).isEqualTo(r);
    }

    @Test
    void you_cannot_dismiss_yourself() {
        assertThatThrownBy(() -> svc.dismiss(me, me, false)).isInstanceOf(BadRequestException.class);
        UUID x = UUID.randomUUID();
        svc.dismiss(me, x, true);
        verify(q).dismiss(me, x, true);
    }

    static StoryByAuthorEntity story(UUID author) {
        StoryByAuthorEntity s = new StoryByAuthorEntity();
        s.setAuthorId(author);
        s.setCreatedAt(Instant.now().minusSeconds(600));
        s.setExpiresAt(Instant.now().plusSeconds(3600));
        s.setVisibility("PUBLIC");
        return s;
    }
}
