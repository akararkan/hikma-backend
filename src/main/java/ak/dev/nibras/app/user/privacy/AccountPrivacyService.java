package ak.dev.nibras.app.user.privacy;

import ak.dev.nibras.app.common.enums.AuditAction;
import ak.dev.nibras.app.user.entity.Notification;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.entity.UserFollow;
import ak.dev.nibras.app.user.entity.UserFollowId;
import ak.dev.nibras.app.user.enums.NotificationType;
import ak.dev.nibras.app.user.repository.UserFollowRepository;
import ak.dev.nibras.app.user.repository.UserRepository;
import ak.dev.nibras.app.user.service.NotificationDispatcher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Private accounts and follow requests (docs/privacy/PRIVATE_ACCOUNTS.md). The {@link PrivateAccounts} half is the
 * read-side gate every content path calls; the rest is the request lifecycle.
 *
 * <p>Fast path: until at least one account is private, {@link #hiddenFor} returns without touching the follow graph.
 * Each instance re-checks "are there any private accounts?" every {@code anyPrivateCacheSeconds}; a switch made on
 * this instance resets it at once. A switch made on ANOTHER instance becomes visible here within that window — only
 * for the very first private account (once any exist the fast path is off and every check reads the database).</p>
 */
@Slf4j
@Service
public class AccountPrivacyService implements PrivateAccounts {

    public enum Privacy { PUBLIC, PRIVATE }

    public record SettingsView(Privacy accountPrivacy, boolean autoApproveOnPublic, long pendingRequests,
                               Integer approvedOnSwitch) { }

    /** Result of a follow attempt on a private account. */
    public record RequestOutcome(boolean created) { }

    private final AccountPrivacyStore store;
    private final PrivateAccountProperties props;
    private final UserFollowRepository followRepo;
    private final UserRepository userRepo;
    private final ObjectProvider<NotificationDispatcher> dispatcher;
    private final ObjectProvider<CacheManager> caches;
    private final ObjectProvider<FollowSideEffects> sideEffects;
    private final Clock clock;

    /** Published (after commit) when an account's privacy actually flips: aggregate counts rebalance on it. */
    public record PrivacySwitched(UUID userId, boolean nowPrivate) { }

    private org.springframework.context.ApplicationEventPublisher events;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setEvents(org.springframework.context.ApplicationEventPublisher events) { this.events = events; }

    private volatile Instant anyPrivateCheckedAt = Instant.EPOCH;
    private volatile boolean anyPrivate = true;

    @org.springframework.beans.factory.annotation.Autowired
    public AccountPrivacyService(AccountPrivacyStore store, PrivateAccountProperties props,
                                 UserFollowRepository followRepo, UserRepository userRepo,
                                 ObjectProvider<NotificationDispatcher> dispatcher,
                                 ObjectProvider<CacheManager> caches,
                                 ObjectProvider<FollowSideEffects> sideEffects) {
        this(store, props, followRepo, userRepo, dispatcher, caches, sideEffects, Clock.systemUTC());
    }

    AccountPrivacyService(AccountPrivacyStore store, PrivateAccountProperties props,
                          UserFollowRepository followRepo, UserRepository userRepo,
                          ObjectProvider<NotificationDispatcher> dispatcher, ObjectProvider<CacheManager> caches,
                          ObjectProvider<FollowSideEffects> sideEffects, Clock clock) {
        this.store = store; this.props = props; this.followRepo = followRepo; this.userRepo = userRepo;
        this.dispatcher = dispatcher; this.caches = caches; this.sideEffects = sideEffects; this.clock = clock;
    }

    // ══════════════════════════════════════════════════════════════════════
    //  Read side (PrivateAccounts)
    // ══════════════════════════════════════════════════════════════════════

    boolean anyPrivate() {
        Instant now = clock.instant();
        if (Duration.between(anyPrivateCheckedAt, now).getSeconds() < Math.max(0, props.getAnyPrivateCacheSeconds())) {
            return anyPrivate;
        }
        try {
            anyPrivate = store.privateCount() > 0;
        } catch (Exception e) {
            anyPrivate = true;                      // fail closed: assume private accounts exist and check properly
            log.debug("[PRIVACY] private-count check failed: {}", e.getMessage());
        }
        anyPrivateCheckedAt = now;
        return anyPrivate;
    }

    private void resetFastPath() { anyPrivateCheckedAt = Instant.EPOCH; }

    @Override
    public boolean isPrivate(UUID userId) {
        if (userId == null || !anyPrivate()) return false;
        return store.privateAmong(List.of(userId)).contains(userId);
    }

    @Override
    public Set<UUID> privateAmong(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty() || !anyPrivate()) return Set.of();
        return store.privateAmong(ids);
    }

    @Override
    public Set<UUID> hiddenFor(UUID viewer, Collection<UUID> owners) {
        if (!props.isEnforce() || owners == null || owners.isEmpty()) return Set.of();
        Set<UUID> others = new LinkedHashSet<>();
        for (UUID o : owners) if (o != null && !o.equals(viewer)) others.add(o);
        if (others.isEmpty()) return Set.of();
        Set<UUID> priv;
        try {
            priv = privateAmong(others);
        } catch (Exception e) {
            // Fail closed on a database error: hide everything that MIGHT be private. Public accounts are hidden
            // too for this one call, which is the safe direction (an empty page, never a leak).
            log.warn("[PRIVACY] private lookup failed, hiding {} owner(s): {}", others.size(), e.getMessage());
            return others;
        }
        if (priv.isEmpty()) return Set.of();
        if (viewer == null) return priv;
        Set<UUID> hidden = new HashSet<>(priv);
        hidden.removeAll(store.followedAmong(viewer, priv));
        return hidden;
    }

    /** Follow state from {@code viewer} to each of {@code ids} (§1.1). Anonymous viewer → NONE for all. */
    public Map<UUID, FollowState> followStates(UUID viewer, Collection<UUID> ids) {
        Map<UUID, FollowState> out = new LinkedHashMap<>();
        if (ids == null) return out;
        List<UUID> list = ids.stream().filter(Objects::nonNull).distinct().toList();
        if (viewer == null) { list.forEach(id -> out.put(id, FollowState.NONE)); return out; }
        Set<UUID> iFollow = store.followedAmong(viewer, list);
        Set<UUID> followMe = store.followersAmong(viewer, list);
        Set<UUID> requested = store.requestedAmong(viewer, list);
        for (UUID id : list) {
            out.put(id, FollowState.of(id.equals(viewer), iFollow.contains(id), followMe.contains(id), requested.contains(id)));
        }
        return out;
    }

    /** Of {@code targets}, those {@code requester} has a pending request to. */
    public Set<UUID> requestedAmong(UUID requester, Collection<UUID> targets) {
        return requester == null ? Set.of() : store.requestedAmong(requester, targets);
    }

    public FollowState followState(UUID viewer, UUID target) {
        return target == null ? FollowState.NONE : followStates(viewer, List.of(target)).get(target);
    }

    // ══════════════════════════════════════════════════════════════════════
    //  Settings
    // ══════════════════════════════════════════════════════════════════════

    @Transactional(readOnly = true)
    public SettingsView settings(UUID userId) {
        AccountPrivacyStore.Settings s = store.settings(userId).orElse(null);
        boolean priv = s != null && s.isPrivate();
        boolean auto = s == null ? props.getFollowRequests().isAutoApproveOnPublicDefault() : s.autoApproveOnPublic();
        return new SettingsView(priv ? Privacy.PRIVATE : Privacy.PUBLIC, auto, store.incomingCount(userId), null);
    }

    @Transactional
    public SettingsView update(UUID userId, String accountPrivacy, Boolean autoApproveOnPublic) {
        SettingsView before = settings(userId);
        Privacy next = before.accountPrivacy();
        if (accountPrivacy != null) {
            try { next = Privacy.valueOf(accountPrivacy.trim().toUpperCase(Locale.ROOT)); }
            catch (IllegalArgumentException e) { throw PrivacyErrors.invalidPrivacy(); }
        }
        boolean auto = autoApproveOnPublic != null ? autoApproveOnPublic : before.autoApproveOnPublic();
        store.upsert(userId, next == Privacy.PRIVATE, auto);
        resetFastPath();
        if (next != before.accountPrivacy() && events != null) {
            try { events.publishEvent(new PrivacySwitched(userId, next == Privacy.PRIVATE)); }
            catch (Exception e) { log.warn("[PRIVACY] switch event for {} not published: {}", userId, e.getMessage()); }
        }

        Integer approved = null;
        if (before.accountPrivacy() == Privacy.PRIVATE && next == Privacy.PUBLIC && auto) {
            approved = approveAllInternal(userId);
        }
        evictFollowCaches();
        log.info("[PRIVACY] user {} account privacy {} → {} (auto-approve={}, approved={})",
                userId, before.accountPrivacy(), next, auto, approved);
        SettingsView after = settings(userId);
        return new SettingsView(after.accountPrivacy(), after.autoApproveOnPublic(), after.pendingRequests(), approved);
    }

    // ══════════════════════════════════════════════════════════════════════
    //  Requests
    // ══════════════════════════════════════════════════════════════════════

    /**
     * A follow attempt on a PRIVATE account (the caller has already checked self, block and the locked profile).
     * Idempotent: a repeated attempt returns {@code created=false} and sends no second notification.
     */
    @Transactional
    public RequestOutcome request(UUID requester, UUID target) {
        if (store.requestExists(requester, target)) return new RequestOutcome(false);
        int limit = Math.max(1, props.getFollowRequests().getRatePerHour());
        if (store.createdSince(requester, clock.instant().minus(Duration.ofHours(1))) >= limit) {
            throw PrivacyErrors.rateLimited(limit);
        }
        boolean created = store.insertRequest(requester, target);
        if (created) notify(target, requester, NotificationType.FOLLOW_REQUEST,
                "Follow request", "%s (@%s) asked to follow you.");
        return new RequestOutcome(created);
    }

    /** Cancel my own pending request. @return whether one existed. */
    @Transactional
    public boolean cancel(UUID requester, UUID target) {
        return store.deleteRequest(requester, target);
    }

    public boolean hasPendingRequest(UUID requester, UUID target) {
        return requester != null && target != null && store.requestExists(requester, target);
    }

    /** Approve one request: the requester becomes a follower. */
    @Transactional
    public void approve(UUID owner, UUID requester) {
        if (!store.deleteRequest(requester, owner)) throw PrivacyErrors.requestNotFound();
        createFollow(requester, owner);
        evictFollowCaches();
    }

    /** Decline one request. The requester is not told. */
    @Transactional
    public void decline(UUID owner, UUID requester) {
        if (!store.deleteRequest(requester, owner)) throw PrivacyErrors.requestNotFound();
    }

    @Transactional
    public int approveAll(UUID owner) {
        int n = approveAllInternal(owner);
        evictFollowCaches();
        return n;
    }

    private int approveAllInternal(UUID owner) {
        int n = 0;
        for (UUID requester : store.allIncoming(owner)) {
            if (store.deleteRequest(requester, owner)) { createFollow(requester, owner); n++; }
        }
        return n;
    }

    /** Remove one of my followers (silent). @return whether they followed me. */
    @Transactional
    public boolean removeFollower(UUID owner, UUID follower) {
        UserFollowId id = new UserFollowId(follower, owner);
        if (!followRepo.existsById(id)) return false;
        followRepo.deleteById(id);
        evictFollowCaches();
        FollowSideEffects fx = sideEffects.getIfAvailable();
        if (fx != null) fx.afterUnfollow(follower, owner);
        return true;
    }

    /** A block in either direction ends any pending request between the two. */
    public void onBlocked(UUID a, UUID b) {
        try { store.deleteBetween(a, b); }
        catch (Exception e) { log.warn("[PRIVACY] could not clear requests on block {}↔{}: {}", a, b, e.getMessage()); }
    }

    public long incomingCount(UUID owner) { return store.incomingCount(owner); }

    public List<AccountPrivacyStore.RequestRow> incoming(UUID owner, int page, int size) {
        int s = clampSize(size);
        return store.incoming(owner, Math.max(0, page) * s, s);
    }

    public List<AccountPrivacyStore.RequestRow> outgoing(UUID requester, int page, int size) {
        int s = clampSize(size);
        return store.outgoing(requester, Math.max(0, page) * s, s);
    }

    public long outgoingCount(UUID requester) { return store.outgoingCount(requester); }

    public int clampSize(int size) {
        return Math.max(1, Math.min(size <= 0 ? 20 : size, Math.max(1, props.getFollowRequests().getMaxPageSize())));
    }

    // ══════════════════════════════════════════════════════════════════════

    private void createFollow(UUID follower, UUID owner) {
        UserFollowId fid = new UserFollowId(follower, owner);
        if (!followRepo.existsById(fid)) {
            UserFollow follow = UserFollow.builder().id(fid).build();
            follow.audit(AuditAction.FOLLOW, "Follow request approved");
            followRepo.insert(follow);
        }
        notify(follower, owner, NotificationType.FOLLOW_REQUEST_APPROVED,
                "Follow request approved", "%s (@%s) approved your follow request.");
        FollowSideEffects fx = sideEffects.getIfAvailable();
        if (fx != null) fx.afterFollow(follower, owner);
    }

    private void notify(UUID recipientId, UUID actorId, NotificationType type, String title, String bodyFormat) {
        NotificationDispatcher d = dispatcher.getIfAvailable();
        if (d == null) return;
        try {
            Optional<User> recipient = userRepo.findActiveById(recipientId);
            Optional<User> actor = userRepo.findActiveById(actorId);
            if (recipient.isEmpty() || actor.isEmpty()) return;
            d.dispatch(Notification.builder()
                    .user(recipient.get())
                    .actor(actor.get())
                    .type(type)
                    .title(title)
                    .body(bodyFormat.formatted(actor.get().getFullName(), actor.get().getUsername()))
                    .resourceId(actorId)
                    .resourceType("User")
                    .build());
        } catch (Exception e) {
            log.warn("[PRIVACY] {} notification to {} failed: {}", type, recipientId, e.getMessage());
        }
    }

    private void evictFollowCaches() {
        CacheManager cm = caches.getIfAvailable();
        if (cm == null) return;
        for (String name : List.of("user-following-ids")) {
            try { Cache c = cm.getCache(name); if (c != null) c.clear(); }
            catch (Exception e) { log.debug("[PRIVACY] cache {} evict failed: {}", name, e.getMessage()); }
        }
    }

    /** Erase all privacy rows of a user (account erasure). */
    public int eraseUser(UUID userId) {
        int n = store.eraseUser(userId);
        resetFastPath();
        return n;
    }

    /** Sweeper hook. */
    public int purgeExpired() {
        int ttl = props.getFollowRequests().getTtlDays();
        if (ttl <= 0) return 0;
        return store.purgeOlderThan(clock.instant().minus(Duration.ofDays(ttl)));
    }
}
