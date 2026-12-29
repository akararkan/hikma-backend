package ak.dev.nibras.app.user.privacy;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.user.entity.Notification;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.entity.UserFollow;
import ak.dev.nibras.app.user.entity.UserFollowId;
import ak.dev.nibras.app.user.enums.NotificationType;
import ak.dev.nibras.app.user.repository.UserFollowRepository;
import ak.dev.nibras.app.user.repository.UserRepository;
import ak.dev.nibras.app.user.service.NotificationDispatcher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** The request lifecycle and the read-side gate of {@link AccountPrivacyService} with a mocked store. */
@SuppressWarnings("unchecked")
class AccountPrivacyServiceTest {

    final UUID owner = UUID.randomUUID();
    final UUID follower = UUID.randomUUID();
    final UUID stranger = UUID.randomUUID();
    final UUID publicUser = UUID.randomUUID();

    AccountPrivacyStore store;
    PrivateAccountProperties props;
    UserFollowRepository followRepo;
    UserRepository userRepo;
    NotificationDispatcher dispatcher;
    Cache followingCache;
    FollowSideEffects fx;
    AccountPrivacyService svc;

    @BeforeEach
    void setUp() {
        store = mock(AccountPrivacyStore.class);
        props = new PrivateAccountProperties();
        props.setAnyPrivateCacheSeconds(0);                  // no fast-path caching inside a test
        followRepo = mock(UserFollowRepository.class);
        userRepo = mock(UserRepository.class);
        dispatcher = mock(NotificationDispatcher.class);
        fx = mock(FollowSideEffects.class);
        CacheManager cm = mock(CacheManager.class);
        followingCache = mock(Cache.class);
        when(cm.getCache("user-following-ids")).thenReturn(followingCache);
        for (UUID u : List.of(owner, follower, stranger, publicUser)) {
            User user = mock(User.class);
            when(user.getId()).thenReturn(u);
            when(user.getUsername()).thenReturn("u" + u.toString().substring(0, 4));
            when(user.getFullName()).thenReturn("User " + u.toString().substring(0, 4));
            when(userRepo.findActiveById(u)).thenReturn(Optional.of(user));
        }
        // The world: owner is PRIVATE; follower follows owner; stranger and publicUser don't.
        when(store.privateCount()).thenReturn(1L);
        when(store.privateAmong(anyCollection())).thenAnswer(inv -> {
            Collection<UUID> ids = inv.getArgument(0);
            Set<UUID> out = new HashSet<>();
            if (ids.contains(owner)) out.add(owner);
            return out;
        });
        when(store.followedAmong(any(), anyCollection())).thenAnswer(inv -> {
            UUID viewer = inv.getArgument(0);
            Collection<UUID> ids = inv.getArgument(1);
            return follower.equals(viewer) && ids.contains(owner) ? Set.of(owner) : Set.of();
        });
        svc = new AccountPrivacyService(store, props, followRepo, userRepo, provider(dispatcher), provider(cm),
                provider(fx), Clock.fixed(Instant.parse("2026-12-20T10:00:00Z"), ZoneOffset.UTC));
    }

    static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(value);
        return p;
    }

    // ── read side: the visibility matrix ─────────────────────────────────────

    @Test
    void privateOwnerIsHiddenFromAnonymousAndNonFollowersOnly() {
        assertEquals(Set.of(owner), svc.hiddenFor(null, List.of(owner)), "anonymous");
        assertEquals(Set.of(owner), svc.hiddenFor(stranger, List.of(owner)), "non-follower");
        assertEquals(Set.of(), svc.hiddenFor(follower, List.of(owner)), "approved follower");
        assertEquals(Set.of(), svc.hiddenFor(owner, List.of(owner)), "self");
        assertEquals(Set.of(), svc.hiddenFor(stranger, List.of(publicUser)), "public accounts are never hidden");
        assertTrue(svc.canSee(follower, owner));
        assertFalse(svc.canSee(stranger, owner));
        assertTrue(svc.canSee(stranger, null));
    }

    @Test
    void aPendingRequestGrantsNothing() {
        when(store.requestedAmong(eq(stranger), anyCollection())).thenReturn(Set.of(owner));
        assertFalse(svc.canSee(stranger, owner));
        assertEquals(FollowState.REQUESTED, svc.followState(stranger, owner));
    }

    @Test
    void mixedBatchHidesOnlyThePrivateUnfollowedOwners() {
        assertEquals(Set.of(owner), svc.hiddenFor(stranger, List.of(owner, publicUser)));
    }

    @Test
    void fastPathSkipsTheGraphWhenNoAccountIsPrivate() {
        when(store.privateCount()).thenReturn(0L);
        assertEquals(Set.of(), svc.hiddenFor(stranger, List.of(owner)));
        verify(store, never()).privateAmong(anyCollection());
        verify(store, never()).followedAmong(any(), anyCollection());
    }

    @Test
    void enforcementSwitchOffHidesNothing() {
        props.setEnforce(false);
        assertEquals(Set.of(), svc.hiddenFor(stranger, List.of(owner)));
    }

    @Test
    void databaseErrorFailsClosed() {
        when(store.privateAmong(anyCollection())).thenThrow(new RuntimeException("db down"));
        assertEquals(Set.of(owner, publicUser), svc.hiddenFor(stranger, List.of(owner, publicUser)),
                "on a lookup failure everything that MIGHT be private is hidden");
    }

    // ── requests ─────────────────────────────────────────────────────────────

    @Test
    void requestCreatesOnceAndNotifiesOnce() {
        when(store.requestExists(stranger, owner)).thenReturn(false, true);
        when(store.insertRequest(stranger, owner)).thenReturn(true);
        assertTrue(svc.request(stranger, owner).created());
        assertFalse(svc.request(stranger, owner).created());
        ArgumentCaptor<Notification> n = ArgumentCaptor.forClass(Notification.class);
        verify(dispatcher, times(1)).dispatch(n.capture());
        assertEquals(NotificationType.FOLLOW_REQUEST, n.getValue().getType());
        assertEquals(owner, n.getValue().getUser().getId());
        verify(store, times(1)).insertRequest(stranger, owner);
    }

    @Test
    void requestRateLimit() {
        props.getFollowRequests().setRatePerHour(2);
        when(store.createdSince(eq(stranger), any())).thenReturn(2);
        AppException ex = assertThrows(AppException.class, () -> svc.request(stranger, owner));
        assertEquals("FOLLOW_REQUEST_RATE_LIMITED", ex.getErrorCode());
        verify(store, never()).insertRequest(any(), any());
    }

    @Test
    void approveCreatesTheFollowNotifiesTheRequesterAndEvictsCaches() {
        when(store.deleteRequest(stranger, owner)).thenReturn(true);
        when(followRepo.existsById(any())).thenReturn(false);
        svc.approve(owner, stranger);
        ArgumentCaptor<UserFollow> f = ArgumentCaptor.forClass(UserFollow.class);
        verify(followRepo).insert(f.capture());
        assertEquals(new UserFollowId(stranger, owner), f.getValue().getId());
        ArgumentCaptor<Notification> n = ArgumentCaptor.forClass(Notification.class);
        verify(dispatcher).dispatch(n.capture());
        assertEquals(NotificationType.FOLLOW_REQUEST_APPROVED, n.getValue().getType());
        assertEquals(stranger, n.getValue().getUser().getId());
        verify(followingCache).clear();
        verify(fx).afterFollow(stranger, owner);
    }

    @Test
    void approveOrDeclineWithoutARequestIs404() {
        when(store.deleteRequest(any(), any())).thenReturn(false);
        assertEquals("FOLLOW_REQUEST_NOT_FOUND", assertThrows(AppException.class, () -> svc.approve(owner, stranger)).getErrorCode());
        assertEquals("FOLLOW_REQUEST_NOT_FOUND", assertThrows(AppException.class, () -> svc.decline(owner, stranger)).getErrorCode());
        verify(followRepo, never()).insert(any());
    }

    @Test
    void declineIsSilent() {
        when(store.deleteRequest(stranger, owner)).thenReturn(true);
        svc.decline(owner, stranger);
        verifyNoInteractions(dispatcher);
        verify(followRepo, never()).insert(any());
    }

    @Test
    void approveAllApprovesEveryPendingRequest() {
        UUID other = UUID.randomUUID();
        when(store.allIncoming(owner)).thenReturn(List.of(stranger, other));
        when(store.deleteRequest(any(), eq(owner))).thenReturn(true);
        assertEquals(2, svc.approveAll(owner));
        verify(followRepo, times(2)).insert(any());
    }

    @Test
    void switchingPrivateToPublicAutoApprovesPendingRequests() {
        when(store.settings(owner)).thenReturn(Optional.of(new AccountPrivacyStore.Settings(true, true)),
                Optional.of(new AccountPrivacyStore.Settings(false, true)));
        when(store.allIncoming(owner)).thenReturn(List.of(stranger));
        when(store.deleteRequest(stranger, owner)).thenReturn(true);
        var v = svc.update(owner, "PUBLIC", null);
        assertEquals(1, v.approvedOnSwitch());
        verify(store).upsert(owner, false, true);
        verify(followRepo).insert(any());
    }

    @Test
    void switchingToPublicWithoutAutoApproveKeepsRequests() {
        when(store.settings(owner)).thenReturn(Optional.of(new AccountPrivacyStore.Settings(true, false)),
                Optional.of(new AccountPrivacyStore.Settings(false, false)));
        var v = svc.update(owner, "public", null);
        assertNull(v.approvedOnSwitch());
        verify(store, never()).allIncoming(any());
        verify(followRepo, never()).insert(any());
    }

    @Test
    void goingPrivateKeepsFollowersAndRejectsUnknownValues() {
        when(store.settings(owner)).thenReturn(Optional.empty(), Optional.of(new AccountPrivacyStore.Settings(true, true)));
        var v = svc.update(owner, "PRIVATE", null);
        assertEquals(AccountPrivacyService.Privacy.PRIVATE, v.accountPrivacy());
        verify(followRepo, never()).deleteById(any());
        assertEquals("INVALID_ACCOUNT_PRIVACY",
                assertThrows(AppException.class, () -> svc.update(owner, "SECRET", null)).getErrorCode());
    }

    @Test
    void removeFollowerIsSilentAndIdempotent() {
        when(followRepo.existsById(new UserFollowId(follower, owner))).thenReturn(true, false);
        assertTrue(svc.removeFollower(owner, follower));
        assertFalse(svc.removeFollower(owner, follower));
        verify(followRepo, times(1)).deleteById(new UserFollowId(follower, owner));
        verifyNoInteractions(dispatcher);
    }

    @Test
    void blockClearsRequestsBothWays() {
        svc.onBlocked(owner, stranger);
        verify(store).deleteBetween(owner, stranger);
    }

    @Test
    void erasureAndTtl() {
        svc.eraseUser(stranger);
        verify(store).eraseUser(stranger);
        assertEquals(0, svc.purgeExpired(), "ttl 0 = never expire");
        verify(store, never()).purgeOlderThan(any());
        props.getFollowRequests().setTtlDays(30);
        svc.purgeExpired();
        verify(store).purgeOlderThan(Instant.parse("2026-11-20T10:00:00Z"));
    }

    @Test
    void followStatesBatch() {
        when(store.followersAmong(eq(stranger), anyCollection())).thenReturn(Set.of(publicUser));
        when(store.requestedAmong(eq(stranger), anyCollection())).thenReturn(Set.of(owner));
        Map<UUID, FollowState> m = svc.followStates(stranger, List.of(owner, publicUser, stranger));
        assertEquals(FollowState.REQUESTED, m.get(owner));
        assertEquals(FollowState.FOLLOWS_YOU, m.get(publicUser));
        assertEquals(FollowState.SELF, m.get(stranger));
        assertEquals(FollowState.NONE, svc.followStates(null, List.of(owner)).get(owner));
    }
}
