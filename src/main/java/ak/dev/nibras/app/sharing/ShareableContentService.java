package ak.dev.nibras.app.sharing;

import ak.dev.nibras.app.feed.reels.viewer.ReelMetaStore;
import ak.dev.nibras.app.moderation.safety.MediaHoldService;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryLookupEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryLookupRepository;
import ak.dev.nibras.app.sharing.ShareMatrix.Unavailable;
import ak.dev.nibras.app.sharing.ShareMatrix.Visibility;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.privacy.PrivateAccounts;
import ak.dev.nibras.app.user.repository.UserBlockRepository;
import ak.dev.nibras.app.user.repository.UserFollowRepository;
import ak.dev.nibras.app.user.repository.UserRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * THE one place that answers "may this viewer see / share this item, and what may a card show?" — used by the share
 * options, the send path, the short-link resolver, the web landing pages and the chat share card. It fails CLOSED:
 * a lookup that throws, an unapproved status, a held media asset or a private author all mean "not available".
 */
@Slf4j
@Service
public class ShareableContentService {

    private static final Pattern TAG = Pattern.compile("^[\\p{L}\\p{N}_]{1,64}$");
    static final int CAPTION_MAX = 140;

    private final PostByIdRepository posts;
    private final StoryLookupRepository stories;
    private final ReelMetaStore reelMeta;
    private final UserRepository users;
    private final UserBlockRepository blocks;
    private final UserFollowRepository follows;
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ObjectProvider<PrivateAccounts> privateAccounts;
    private final ObjectProvider<MediaHoldService> holds;

    public ShareableContentService(PostByIdRepository posts, StoryLookupRepository stories, ReelMetaStore reelMeta,
                                   UserRepository users, UserBlockRepository blocks, UserFollowRepository follows,
                                   NamedParameterJdbcTemplate jdbc, ObjectMapper json,
                                   ObjectProvider<PrivateAccounts> privateAccounts, ObjectProvider<MediaHoldService> holds) {
        this.posts = posts; this.stories = stories; this.reelMeta = reelMeta; this.users = users; this.blocks = blocks;
        this.follows = follows; this.jdbc = jdbc; this.json = json; this.privateAccounts = privateAccounts; this.holds = holds;
    }

    /** @param idOrName UUID (post/reel/story/user), a username (PROFILE) or the tag text (TAG) */
    public ShareableContent resolve(ShareContentType type, String idOrName, UUID viewer) {
        try {
            return switch (type) {
                case POST, REEL -> resolvePost(type, parse(idOrName), viewer);
                case STORY -> resolveStory(parse(idOrName), viewer);
                case PROFILE -> resolveProfile(idOrName, viewer);
                case TAG -> resolveTag(idOrName);
            };
        } catch (Exception e) {
            log.debug("[SHARE] resolve {} {} failed closed: {}", type, idOrName, e.toString());
            return ShareableContent.unavailable(type, null, Unavailable.NOT_FOUND);
        }
    }

    public ShareableContent resolve(ShareContentType type, UUID id, UUID viewer) {
        return resolve(type, id == null ? null : id.toString(), viewer);
    }

    // ── post / reel ─────────────────────────────────────────────────────────

    private ShareableContent resolvePost(ShareContentType type, UUID id, UUID viewer) {
        if (id == null) return ShareableContent.unavailable(type, null, Unavailable.NOT_FOUND);
        PostByIdEntity post = posts.findById(id).orElse(null);
        if (post == null) return ShareableContent.unavailable(type, id, Unavailable.NOT_FOUND);
        boolean isReel = "REEL".equalsIgnoreCase(post.getPostType());
        if ((type == ShareContentType.REEL) != isReel) return ShareableContent.unavailable(type, id, Unavailable.NOT_FOUND);
        String status = post.getStatus() == null ? "PUBLISHED" : post.getStatus().toUpperCase();
        if (status.equals("DELETED") || status.equals("REMOVED")) return ShareableContent.unavailable(type, id, Unavailable.REMOVED);

        User author = users.findActiveById(post.getAuthorId()).orElse(null);
        if (author == null) return ShareableContent.unavailable(type, id, Unavailable.REMOVED);

        // text moderation v2: a LIMITED caption is treated like a held post by every share card, OG tag and server-rendered page
        boolean limited = Boolean.TRUE.equals(post.getLimited());
        boolean approved = status.equals("PUBLISHED") && !mediaHeld(post) && !limited;
        Visibility vis = visibility(post.getVisibility());
        boolean owner = viewer != null && viewer.equals(post.getAuthorId());
        boolean authorPrivate = isPrivate(post.getAuthorId());

        boolean sharingAllowed = true;
        boolean storyReshare = true;
        if (isReel) {
            ReelMetaStore.Meta m = reelMeta.one(id).orElse(null);
            if (m != null) {
                if (m.archived()) return ShareableContent.unavailable(type, id, Unavailable.REMOVED);
                sharingAllowed = m.shareAllowed();
            }
        }
        Boolean[] flags = shareSettings(type, id);
        if (flags[0] != null) sharingAllowed = sharingAllowed && flags[0];
        if (flags[1] != null) storyReshare = flags[1];

        boolean canSee = canSee(viewer, post.getAuthorId(), vis, authorPrivate);
        boolean publicSafe = approved && vis == Visibility.PUBLIC && !authorPrivate && sharingAllowed;

        String thumb = null;
        if (approved) {
            thumb = firstNonBlank(isReel ? coverOf(id) : null, post.getThumbnailUrl(), firstImage(post));
        }
        Integer w = null, h = null; Double aspect = null;
        if (post.getLayoutJson() != null) {
            try {
                JsonNode n = json.readTree(post.getLayoutJson());
                w = intOf(n, "width"); h = intOf(n, "height");
                if (w != null && h != null && h > 0) aspect = Math.round(w * 10000.0 / h) / 10000.0;
                else if (n.hasNonNull("aspectRatio")) aspect = n.get("aspectRatio").asDouble();
            } catch (Exception ignored) { /* layout is optional */ }
        }
        Integer carousel = post.getMediaUrls() != null && post.getMediaUrls().size() > 1 ? post.getMediaUrls().size() : null;

        return new ShareableContent(type, id, null, true, approved, vis, author.getId(), author.getUsername(),
                author.getFullName(), author.getProfileImage(), limited ? null : clip(post.getTextContent()), thumb, w, h, aspect, null,
                carousel, sharingAllowed, storyReshare, owner, canSee, publicSafe, null);
    }

    // ── story ───────────────────────────────────────────────────────────────

    private ShareableContent resolveStory(UUID id, UUID viewer) {
        if (id == null) return ShareableContent.unavailable(ShareContentType.STORY, null, Unavailable.NOT_FOUND);
        StoryLookupEntity s = stories.findById(id).orElse(null);
        if (s == null) return ShareableContent.unavailable(ShareContentType.STORY, id, Unavailable.NOT_FOUND);
        if (s.getExpiresAt() != null && s.getExpiresAt().isBefore(Instant.now()))
            return ShareableContent.unavailable(ShareContentType.STORY, id, Unavailable.REMOVED);
        User author = users.findActiveById(s.getAuthorId()).orElse(null);
        if (author == null) return ShareableContent.unavailable(ShareContentType.STORY, id, Unavailable.REMOVED);
        boolean approved = s.getModerationStatus() == null || "APPROVED".equalsIgnoreCase(s.getModerationStatus());
        boolean owner = viewer != null && viewer.equals(s.getAuthorId());
        // Stories are only ever shared by their owner (brief §10.1): nobody else may see them through a share card.
        return new ShareableContent(ShareContentType.STORY, id, null, true, approved, Visibility.ONLY_ME, author.getId(),
                author.getUsername(), author.getFullName(), author.getProfileImage(), null, null, null, null, null, null, null,
                false, false, owner, owner, false, null);
    }

    // ── profile / tag ───────────────────────────────────────────────────────

    private ShareableContent resolveProfile(String idOrName, UUID viewer) {
        if (idOrName == null || idOrName.isBlank()) return ShareableContent.unavailable(ShareContentType.PROFILE, null, Unavailable.NOT_FOUND);
        UUID uid = parse(idOrName);
        User u = uid != null ? users.findActiveById(uid).orElse(null)
                : users.findByUsernameAndDeletedAtIsNull(idOrName.startsWith("@") ? idOrName.substring(1) : idOrName).orElse(null);
        if (u == null) return ShareableContent.unavailable(ShareContentType.PROFILE, uid, Unavailable.NOT_FOUND);
        boolean blocked = viewer != null && !viewer.equals(u.getId()) && blocks.isBlockedBetween(viewer, u.getId());
        boolean priv = isPrivate(u.getId());
        boolean owner = viewer != null && viewer.equals(u.getId());
        boolean pub = !priv && !blocked;
        return new ShareableContent(ShareContentType.PROFILE, u.getId(), null, true, true, priv ? Visibility.FOLLOWERS_ONLY : Visibility.PUBLIC,
                u.getId(), u.getUsername(), u.getFullName(), u.getProfileImage(), null, u.getProfileImage(), null, null, null, null, null,
                true, false, owner, !blocked, pub, blocked ? Unavailable.BLOCKED : null);
    }

    private ShareableContent resolveTag(String tag) {
        String t = tag == null ? "" : (tag.startsWith("#") ? tag.substring(1) : tag).trim().toLowerCase();
        if (!TAG.matcher(t).matches()) return ShareableContent.unavailable(ShareContentType.TAG, null, Unavailable.NOT_FOUND);
        return new ShareableContent(ShareContentType.TAG, null, t, true, true, Visibility.PUBLIC, null, null, null, null,
                "#" + t, null, null, null, null, null, null, true, false, false, true, true, null);
    }

    // ── viewer rules (pure enough to unit-test through the package-private helper) ──

    boolean canSee(UUID viewer, UUID authorId, Visibility vis, boolean authorPrivate) {
        if (viewer != null && viewer.equals(authorId)) return true;
        if (viewer != null && blocks.isBlockedBetween(viewer, authorId)) return false;
        if (vis == Visibility.ONLY_ME) return false;
        if (vis == Visibility.FOLLOWERS_ONLY) return viewer != null && follows.isFollowing(viewer, authorId);
        if (authorPrivate) return viewer != null && follows.isFollowing(viewer, authorId);
        return true;
    }

    /** Can this specific person (a recipient) open the item — used to refuse friends-only shares to outsiders. */
    public boolean recipientCanSee(ShareableContent c, UUID recipient) {
        if (!c.found() || !c.approved()) return false;
        return switch (c.type()) {
            case POST, REEL -> canSee(recipient, c.authorId(), c.visibility(), isPrivate(c.authorId()));
            case PROFILE -> !blocks.isBlockedBetween(recipient, c.id());
            case TAG -> true;
            case STORY -> recipient.equals(c.authorId());
        };
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private boolean isPrivate(UUID userId) {
        PrivateAccounts pa = privateAccounts.getIfAvailable();
        if (pa == null) return false;
        try { return pa.isPrivate(userId); } catch (Exception e) { return true; }          // fail closed
    }

    private boolean mediaHeld(PostByIdEntity post) {
        MediaHoldService h = holds.getIfAvailable();
        if (h == null || post.getMediaIds() == null || post.getMediaIds().isEmpty()) return false;
        for (String id : post.getMediaIds()) {
            UUID asset = parse(id);
            if (asset == null) continue;
            try { if (h.isAssetBlocked(asset)) return true; } catch (Exception e) { return true; }   // fail closed
        }
        return false;
    }

    private Boolean[] shareSettings(ShareContentType type, UUID id) {
        try {
            List<Boolean[]> rows = jdbc.query("SELECT allow_sharing, allow_story_reshare FROM content_share_settings WHERE content_type = :t AND content_id = :i",
                    Map.of("t", type.name(), "i", id), (rs, n) -> new Boolean[]{rs.getBoolean(1), rs.getBoolean(2)});
            return rows.isEmpty() ? new Boolean[]{null, null} : rows.get(0);
        } catch (Exception e) {
            return new Boolean[]{null, null};
        }
    }

    private String coverOf(UUID reelId) { return reelMeta.one(reelId).map(ReelMetaStore.Meta::coverUrl).orElse(null); }

    private static String firstImage(PostByIdEntity p) {
        if (p.getMediaUrls() == null || p.getMediaUrls().isEmpty()) return null;
        for (int i = 0; i < p.getMediaUrls().size(); i++) {
            String type = p.getMediaTypes() != null && p.getMediaTypes().size() > i ? p.getMediaTypes().get(i) : null;
            if (type == null || type.toUpperCase().startsWith("IMAGE")) return p.getMediaUrls().get(i);
        }
        return null;
    }

    private static Integer intOf(JsonNode n, String f) { return n.hasNonNull(f) && n.get(f).canConvertToInt() ? n.get(f).asInt() : null; }

    static Visibility visibility(String raw) {
        if (raw == null || raw.equalsIgnoreCase("PUBLIC")) return Visibility.PUBLIC;
        String v = raw.toUpperCase();
        if (v.equals("FOLLOWERS_ONLY") || v.equals("FOLLOWERS") || v.equals("FRIENDS") || v.equals("FRIENDS_ONLY")) return Visibility.FOLLOWERS_ONLY;
        return Visibility.ONLY_ME;
    }

    static String clip(String s) {
        if (s == null) return null;
        String t = s.strip().replaceAll("\\s+", " ");
        return t.length() <= CAPTION_MAX ? t : t.substring(0, CAPTION_MAX - 1) + "…";
    }

    private static String firstNonBlank(String... v) { for (String s : v) if (s != null && !s.isBlank()) return s; return null; }

    private static UUID parse(String s) {
        if (s == null) return null;
        try { return UUID.fromString(s.trim()); } catch (IllegalArgumentException e) { return null; }
    }
}
