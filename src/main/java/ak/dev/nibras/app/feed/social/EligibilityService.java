package ak.dev.nibras.app.feed.social;

import ak.dev.nibras.app.feed.store.FeedPreferenceStore;
import ak.dev.nibras.app.feed.store.FeedPreferenceStore.Feedback;
import ak.dev.nibras.app.feed.store.ProfileLookup;
import ak.dev.nibras.app.feed.store.ProfileLookup.Profile;
import ak.dev.nibras.app.settings.privacy.service.MuteService;
import ak.dev.nibras.app.user.repository.UserBlockRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * The hard gate (spec §6, §17, rule 1): privacy, permissions, blocks, mutes, moderation state,
 * account state and explicit user preferences. Ranking never overrides it, and it is re-run at
 * delivery time. Three separate questions are kept apart (§17 last paragraph) — this class
 * answers the first two for posts and authors; {@link SocialContextService} answers the third
 * (may THIS friend activity be shown?).
 *
 * <ol>
 *   <li><b>ordinary visibility</b> — status, audience (PUBLIC / FOLLOWERS_ONLY / ONLY_ME), account state;</li>
 *   <li><b>recommendation eligibility</b> — blocks, mutes, hidden posts / authors / topics.</li>
 * </ol>
 */
@Slf4j
@Service
public class EligibilityService {

    /** What eligibility needs to know about one post — independent of where it was loaded from. */
    public record PostFacts(UUID postId, UUID authorId, String status, String visibility,
                            Integer topicId, String entityType) { }

    public enum Denial { NOT_PUBLISHED, AUDIENCE, BLOCKED, MUTED, AUTHOR_INACTIVE, HIDDEN_POST, HIDDEN_AUTHOR, HIDDEN_TOPIC }

    /** The viewer's own negative choices, loaded once per request. */
    public record ViewerFilter(UUID viewer, Set<UUID> blocked, Set<UUID> muted, Set<UUID> mutedActors,
                               Set<UUID> hiddenPosts, Set<UUID> hiddenAuthors, Set<Integer> hiddenTopics,
                               Set<UUID> fewerAuthors, Set<Integer> fewerTopics) {
        public boolean hides(UUID authorId) {
            return authorId != null && (blocked.contains(authorId) || muted.contains(authorId));
        }
    }

    private final UserBlockRepository blockRepo;
    private final MuteService muteService;
    private final FeedPreferenceStore prefs;
    private final ProfileLookup profiles;

    public EligibilityService(UserBlockRepository blockRepo, MuteService muteService,
                              FeedPreferenceStore prefs, ProfileLookup profiles) {
        this.blockRepo = blockRepo; this.muteService = muteService; this.prefs = prefs; this.profiles = profiles;
    }

    /**
     * Private accounts (docs/privacy/PRIVATE_ACCOUNTS.md §2): a private account's posts and reels are eligible only
     * for its owner and approved followers — for every surface that uses this gate (feeds, Reels engine, trending,
     * search and tag pages via {@code VisibilityGate}, feed actions). Unset (unit tests) = nothing is private.
     */
    private ak.dev.nibras.app.user.privacy.PrivateAccounts privateAccounts = ak.dev.nibras.app.user.privacy.PrivateAccounts.NONE;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPrivateAccounts(ak.dev.nibras.app.user.privacy.PrivateAccounts privateAccounts) {
        if (privateAccounts != null) this.privateAccounts = privateAccounts;
    }

    /** Load the viewer's filter sets (blocks both ways, mutes, hidden things, muted friend activity). */
    /**
     * The same filter, built at most ONCE per HTTP request. A search or feed request used to rebuild it (blocks, mutes,
     * muted actors, 90 days of feedback: ~4 statements) in every stage that needed it — 4x in one search. It is
     * memoized on the request, never across requests, so a block, mute or "not interested" made a moment ago is
     * honoured by the very next request. Use it only on READ paths: code that WRITES a preference and then re-reads it
     * inside the same request must call {@link #filterFor} so it sees its own write.
     */
    public ViewerFilter filterForRequest(UUID viewer) {
        org.springframework.web.context.request.RequestAttributes ra =
                org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        if (ra == null || viewer == null) return filterFor(viewer);
        String key = "nibras.viewerFilter." + viewer;
        Object cached = ra.getAttribute(key, org.springframework.web.context.request.RequestAttributes.SCOPE_REQUEST);
        if (cached instanceof ViewerFilter f) return f;
        ViewerFilter f = filterFor(viewer);
        ra.setAttribute(key, f, org.springframework.web.context.request.RequestAttributes.SCOPE_REQUEST);
        return f;
    }

    public ViewerFilter filterFor(UUID viewer) {
        Set<UUID> blocked = new HashSet<>();
        Set<UUID> muted = new HashSet<>();
        try { blocked.addAll(blockRepo.findAllRelatedBlockedIds(viewer)); } catch (Exception e) { log.debug("[ELIG] blocks unavailable: {}", e.getMessage()); }
        try { muted.addAll(muteService.mutedIds(viewer)); } catch (Exception e) { log.debug("[ELIG] mutes unavailable: {}", e.getMessage()); }

        Set<UUID> hiddenPosts = new HashSet<>(), hiddenAuthors = new HashSet<>(), fewerAuthors = new HashSet<>();
        Set<Integer> hiddenTopics = new HashSet<>(), fewerTopics = new HashSet<>();
        for (Feedback f : prefs.activeFeedback(viewer, 90)) {
            boolean hard = "HIDE".equals(f.kind()) || "NOT_INTERESTED".equals(f.kind()) || "REPORT".equals(f.kind());
            boolean soft = "SHOW_FEWER".equals(f.kind());
            switch (f.scope()) {
                case "POST" -> { if (hard && f.postId() != null) hiddenPosts.add(f.postId()); }
                case "AUTHOR" -> {
                    if (f.authorId() == null) break;
                    if (hard) hiddenAuthors.add(f.authorId()); else if (soft) fewerAuthors.add(f.authorId());
                }
                case "TOPIC" -> {
                    if (f.topicId() == null) break;
                    if (hard) hiddenTopics.add(f.topicId()); else if (soft) fewerTopics.add(f.topicId());
                }
                default -> { }
            }
        }
        return new ViewerFilter(viewer, blocked, muted, prefs.mutedActors(viewer),
                hiddenPosts, hiddenAuthors, hiddenTopics, fewerAuthors, fewerTopics);
    }

    /**
     * @param followedAuthors authors the viewer follows (needed for FOLLOWERS_ONLY posts)
     * @return the posts the viewer may be shown; {@code denied} (if non-null) receives the reason per rejected post
     */
    public Set<UUID> eligiblePosts(ViewerFilter f, Collection<PostFacts> posts, Set<UUID> followedAuthors,
                                   Map<UUID, Denial> denied) {
        if (posts == null || posts.isEmpty()) return Set.of();
        List<UUID> authorIds = posts.stream().map(PostFacts::authorId).filter(Objects::nonNull).distinct().toList();
        Map<UUID, Profile> authors = profiles.bulk(authorIds);
        Set<UUID> privateHidden;
        try {
            privateHidden = privateAccounts.hiddenFor(f.viewer(), authorIds);
        } catch (Exception e) {
            log.warn("[ELIG] private-account check failed, denying the batch's authors: {}", e.getMessage());
            privateHidden = new HashSet<>(authorIds);            // fail closed
        }
        Set<UUID> ok = new LinkedHashSet<>();
        for (PostFacts p : posts) {
            Denial d = deny(f, p, followedAuthors, authors.get(p.authorId()));
            if (d == null && p.authorId() != null && privateHidden.contains(p.authorId())) d = Denial.AUDIENCE;
            if (d == null) ok.add(p.postId()); else if (denied != null) denied.put(p.postId(), d);
        }
        return ok;
    }

    Denial deny(ViewerFilter f, PostFacts p, Set<UUID> followed, Profile author) {
        String st = p.status();
        if (st != null && !"PUBLISHED".equalsIgnoreCase(st)) return Denial.NOT_PUBLISHED;
        boolean own = f.viewer().equals(p.authorId());
        if (!own) {
            String vis = p.visibility() == null ? "PUBLIC" : p.visibility().toUpperCase();
            if ("ONLY_ME".equals(vis) || "PRIVATE".equals(vis)) return Denial.AUDIENCE;
            if (("FOLLOWERS_ONLY".equals(vis) || "FOLLOWERS".equals(vis)) && !followed.contains(p.authorId())) return Denial.AUDIENCE;
            if (f.blocked().contains(p.authorId())) return Denial.BLOCKED;
            if (f.muted().contains(p.authorId())) return Denial.MUTED;
            if (author != null && !author.active()) return Denial.AUTHOR_INACTIVE;
            if (f.hiddenAuthors().contains(p.authorId())) return Denial.HIDDEN_AUTHOR;
        }
        if (f.hiddenPosts().contains(p.postId())) return Denial.HIDDEN_POST;
        if (p.topicId() != null && f.hiddenTopics().contains(p.topicId())) return Denial.HIDDEN_TOPIC;
        return null;
    }
}
