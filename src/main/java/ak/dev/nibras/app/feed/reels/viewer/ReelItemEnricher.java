package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.feed.core.SocialModels.FeaturedComment;
import ak.dev.nibras.app.feed.ranking.FeaturedCommentService;
import ak.dev.nibras.app.feed.reels.ReelDtos.Counts;
import ak.dev.nibras.app.feed.reels.ReelDtos.ReelCard;
import ak.dev.nibras.app.feed.reels.ReelDtos.SocialContext;
import ak.dev.nibras.app.feed.reels.viewer.ReelViewerDtos.*;
import ak.dev.nibras.app.feed.social.EligibilityService.ViewerFilter;
import ak.dev.nibras.app.media.service.MediaVariantHydrator;
import ak.dev.nibras.app.media.video.VideoCaptionService;
import ak.dev.nibras.app.moderation.workflow.PostPublicationGate;
import ak.dev.nibras.app.moderation.workflow.WorkflowStatus;
import ak.dev.nibras.app.moderation.workflow.WorkflowStore;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostCounterEntity;
import ak.dev.nibras.app.post.cassandra.entity.SoundEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostCounterRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraSoundService;
import ak.dev.nibras.app.search.text.TagExtractor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns engine cards into Reels-viewer items (spec §9.1): author identity and follow state, the immutable publish
 * time, caption with tags and mentions, sound, media (captions, poster, size), counts incl. saves and reposts, the
 * viewer's own state, the creator's permissions, the featured comment, the "Reposted by" line and — for the creator
 * only — the processing / review status.
 *
 * <p>It is also the last visibility filter of the viewer: archived reels and reels whose author is deleted,
 * deactivated or suspended are dropped for everyone but their creator (spec §3.3, §11 #6–#9). The engine's own hard
 * gate (blocks, mutes, audience, moderation) has already run.</p>
 *
 * <p>Every lookup is an enrichment: if one fails the item is still served with that part empty, never with
 * something wrong.</p>
 */
@Slf4j
@Component
public class ReelItemEnricher {

    /** Handles: the existing username rule {@code [a-zA-Z0-9._-]}. */
    static final Pattern MENTION = Pattern.compile("(?<![\\p{L}\\p{N}_.@])@([A-Za-z0-9._-]{2,40})");

    private final ReelMetaStore meta;
    private final ReelViewerProperties props;
    private final PostByIdRepository posts;
    private final PostCounterRepository counters;
    private final StoryByAuthorRepository stories;
    private final ObjectProvider<MediaVariantHydrator> variants;
    private final ObjectProvider<VideoCaptionService> captions;
    private final ObjectProvider<CassandraSoundService> sounds;
    private final ObjectProvider<FeaturedCommentService> featured;
    private final ObjectProvider<PostPublicationGate> gate;
    private final ObjectProvider<WorkflowStore> workflow;
    /** v2 extras (setter-injected so the v1 constructor and its tests stay as they were). */
    private ObjectProvider<ak.dev.nibras.app.media.video.VideoStore> videoStore;
    private ObjectProvider<ak.dev.nibras.app.research.service.S3StorageService> storage;
    private ObjectProvider<SaveCollectionService> collections;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setExtras(ObjectProvider<ak.dev.nibras.app.media.video.VideoStore> videoStore,
                   ObjectProvider<ak.dev.nibras.app.research.service.S3StorageService> storage,
                   ObjectProvider<SaveCollectionService> collections) {
        this.videoStore = videoStore; this.storage = storage; this.collections = collections;
    }

    /** The viewer's reaction type per reel (heart / fired heart). Optional: without it every like reads as a heart. */
    private ObjectProvider<ak.dev.nibras.app.feed.store.ReactionTypeStore> reactionTypes;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setReactionTypes(ObjectProvider<ak.dev.nibras.app.feed.store.ReactionTypeStore> reactionTypes) {
        this.reactionTypes = reactionTypes;
    }

    public ReelItemEnricher(ReelMetaStore meta, ReelViewerProperties props, PostByIdRepository posts,
                            PostCounterRepository counters, StoryByAuthorRepository stories,
                            ObjectProvider<MediaVariantHydrator> variants, ObjectProvider<VideoCaptionService> captions,
                            ObjectProvider<CassandraSoundService> sounds, ObjectProvider<FeaturedCommentService> featured,
                            ObjectProvider<PostPublicationGate> gate, ObjectProvider<WorkflowStore> workflow) {
        this.meta = meta; this.props = props; this.posts = posts; this.counters = counters; this.stories = stories;
        this.variants = variants; this.captions = captions; this.sounds = sounds; this.featured = featured;
        this.gate = gate; this.workflow = workflow;
    }

    /** Enrich; {@code following} is the viewer's followed set, {@code filter} may be null (no featured comment then). */
    public List<ReelCard> enrich(UUID viewer, Set<UUID> following, ViewerFilter filter, List<ReelCard> cards) {
        if (cards == null || cards.isEmpty()) return cards == null ? List.of() : cards;
        try {
            return doEnrich(viewer, following == null ? Set.of() : following, filter, cards);
        } catch (Exception e) {
            log.warn("[REELS-VIEWER] enrichment failed, serving legacy cards: {}", e.getMessage());
            return cards;
        }
    }

    private List<ReelCard> doEnrich(UUID viewer, Set<UUID> following, ViewerFilter filter, List<ReelCard> cards) {
        List<UUID> ids = cards.stream().map(ReelCard::reelId).toList();
        Map<UUID, PostByIdEntity> postOf = new HashMap<>();
        safe(() -> posts.findAllById(ids).forEach(p -> postOf.put(p.getId(), p)));
        Map<UUID, ReelMetaStore.Meta> metaOf = new HashMap<>(safeMap(() -> meta.bulk(ids)));

        // lazy backfill of publishedAt for reels that predate the viewer (published = created)
        Map<UUID, UUID> needAuthor = new HashMap<>();
        Map<UUID, Instant> needAt = new HashMap<>();
        for (UUID id : ids) {
            PostByIdEntity p = postOf.get(id);
            ReelMetaStore.Meta m = metaOf.get(id);
            if (p != null && "PUBLISHED".equalsIgnoreCase(p.getStatus()) && (m == null || m.publishedAt() == null)) {
                needAuthor.put(id, p.getAuthorId());
                needAt.put(id, p.getCreatedAt());
            }
        }
        if (!needAuthor.isEmpty()) {
            safe(() -> meta.backfillPublished(needAuthor, needAt));
            metaOf.putAll(safeMap(() -> meta.bulk(needAuthor.keySet())));
        }

        Set<UUID> authorIds = new HashSet<>();
        cards.forEach(c -> { if (c.creator() != null && c.creator().id() != null) authorIds.add(c.creator().id()); });
        Map<UUID, ReelMetaStore.Person> people = new HashMap<>(safeMap(() -> meta.people(authorIds)));
        Set<UUID> followsViewer = viewer == null ? Set.of() : safeSet(() -> meta.followersAmong(viewer, authorIds));
        // PA-B: pending follow requests to private accounts → REQUESTED (docs/privacy/PRIVATE_ACCOUNTS.md §1.1)
        ak.dev.nibras.app.user.privacy.AccountPrivacyService privacy = accountPrivacy == null ? null : accountPrivacy.getIfAvailable();
        Set<UUID> requested = viewer == null || privacy == null ? Set.of()
                : safeSet(() -> privacy.requestedAmong(viewer, authorIds));

        Map<UUID, PostCounterEntity> countOf = new HashMap<>();
        safe(() -> counters.findAllById(ids).forEach(c -> countOf.put(c.getPostId(), c)));
        Map<UUID, Long> repostCount = safeMap(() -> meta.repostCounts(ids));
        Set<UUID> reposted = viewer == null ? Set.of() : safeSet(() -> meta.repostedBy(viewer, ids));
        Map<UUID, String> reactionOf = viewer == null || reactionTypes == null ? Map.of() : safeMap(() -> {
            ak.dev.nibras.app.feed.store.ReactionTypeStore store = reactionTypes.getIfAvailable();
            return store == null ? Map.<UUID, String>of() : store.forViewer(viewer, ids);
        });
        Map<UUID, ReelMetaStore.RepostRow> repostLine = safeMap(() -> meta.latestRepostByAny(ids, following));
        Set<UUID> reposters = new HashSet<>();
        repostLine.values().forEach(r -> reposters.add(r.userId()));
        reposters.removeAll(people.keySet());
        if (!reposters.isEmpty()) people.putAll(safeMap(() -> meta.people(reposters)));

        // media: the reel's first video asset
        Map<UUID, UUID> videoAssetOf = new HashMap<>();
        for (UUID id : ids) {
            UUID a = firstVideoAsset(postOf.get(id));
            if (a != null) videoAssetOf.put(id, a);
        }
        Map<UUID, MediaVariantHydrator.VariantSet> variantOf = new HashMap<>();
        MediaVariantHydrator vh = variants.getIfAvailable();
        if (vh != null && !videoAssetOf.isEmpty()) variantOf.putAll(safeMap(() -> vh.load(new HashSet<>(videoAssetOf.values()))));

        // mentions across all captions in one query
        Map<UUID, List<String>> mentionHandles = new HashMap<>();
        Set<String> allHandles = new HashSet<>();
        for (UUID id : ids) {
            List<String> hs = mentions(caption(postOf.get(id), cards, id));
            mentionHandles.put(id, hs);
            hs.forEach(h -> allHandles.add(h.toLowerCase(Locale.ROOT)));
        }
        Map<String, UUID> handleIds = safeMap(() -> meta.idsByHandle(allHandles));

        // v2: remix attribution — the originals' posts and authors
        Set<UUID> remixSources = new HashSet<>();
        metaOf.values().forEach(mm -> { if (mm.remixOfReelId() != null) remixSources.add(mm.remixOfReelId()); });
        Map<UUID, PostByIdEntity> remixPost = new HashMap<>();
        if (!remixSources.isEmpty()) {
            safe(() -> posts.findAllById(remixSources).forEach(p -> remixPost.put(p.getId(), p)));
            Set<UUID> ra = new HashSet<>();
            metaOf.values().forEach(mm -> { if (mm.remixOfAuthorId() != null && !people.containsKey(mm.remixOfAuthorId())) ra.add(mm.remixOfAuthorId()); });
            if (!ra.isEmpty()) people.putAll(safeMap(() -> meta.people(ra)));
        }

        // video rows + their renditions for the whole page in two statements (they were one pair PER REEL: 2N queries)
        Map<UUID, ak.dev.nibras.app.media.video.VideoRow> videoRowOf = Map.of();
        Map<UUID, List<ak.dev.nibras.app.media.video.RenditionRow>> renditionsOf = Map.of();
        var vstore = videoStore == null ? null : videoStore.getIfAvailable();
        if (vstore != null && !videoAssetOf.isEmpty()) {
            Set<UUID> assets = new HashSet<>(videoAssetOf.values());
            videoRowOf = safeMap(() -> vstore.findAll(assets));
            renditionsOf = safeMap(() -> vstore.currentRenditions(assets));
        }

        Map<UUID, List<VideoCaptionService.CaptionView>> captionsOf = Map.of();
        VideoCaptionService capSvc = captions.getIfAvailable();
        if (capSvc != null && !videoAssetOf.isEmpty()) {
            Set<UUID> assets = new HashSet<>(videoAssetOf.values());
            captionsOf = safeMap(() -> capSvc.tracksFor(assets));
        }

        // featured comments for the whole page: one profile lookup + one counter lookup instead of two per card
        Map<UUID, FeaturedComment> featuredOf = new HashMap<>();
        FeaturedCommentService fcs = featured.getIfAvailable();
        if (fcs != null && filter != null && viewer != null) {
            List<FeaturedCommentService.Request> reqs = new ArrayList<>();
            for (ReelCard c : cards) {
                PostByIdEntity p = postOf.get(c.reelId());
                UUID a = c.creator() == null ? (p == null ? null : p.getAuthorId()) : c.creator().id();
                if (a != null) reqs.add(new FeaturedCommentService.Request(c.reelId(), a, Map.of()));
            }
            try {
                fcs.selectAll(viewer, filter, reqs, null).forEach((k, l) -> { if (!l.isEmpty()) featuredOf.put(k, l.get(0)); });
            } catch (Exception e) { log.debug("[REELS-VIEWER] featured comments unavailable: {}", e.getMessage()); }
        }

        Map<UUID, Boolean> storyOf = new HashMap<>();
        List<ReelCard> out = new ArrayList<>(cards.size());
        for (ReelCard c : cards) {
            UUID id = c.reelId();
            PostByIdEntity p = postOf.get(id);
            UUID authorId = c.creator() == null ? (p == null ? null : p.getAuthorId()) : c.creator().id();
            boolean own = viewer != null && viewer.equals(authorId);
            ReelMetaStore.Meta m = metaOf.getOrDefault(id, ReelMetaStore.Meta.defaults(id, authorId));
            ReelMetaStore.Person who = authorId == null ? null : people.get(authorId);

            // last visibility filter (spec §3.3): archived or author gone → only the creator still sees it
            if (!own && (m.archived() || (who != null && !who.active()))) continue;

            Author author = who == null
                    ? new Author(authorId, null, sanitizedName(c.creator() == null ? null : c.creator().displayName()),
                    c.creator() == null ? null : c.creator().avatarUrl(), false, false, followState(viewer, authorId, following, followsViewer, requested))
                    : new Author(authorId, who.handle(), sanitizedName(who.displayName()), who.avatarUrl(), who.verified(),
                    storyOf.computeIfAbsent(authorId, this::hasActiveStory),
                    followState(viewer, authorId, following, followsViewer, requested));

            String text = caption(p, cards, id);
            List<String> tags = TagExtractor.extract(text).stream().map(TagExtractor.ExtractedTag::display).toList();
            List<Mention> mentionList = new ArrayList<>();
            for (String h : mentionHandles.getOrDefault(id, List.of())) {
                UUID uid = handleIds.get(h.toLowerCase(Locale.ROOT));
                if (uid != null && mentionList.stream().noneMatch(x -> x.id().equals(uid))) mentionList.add(new Mention(uid, h));
            }

            MediaVariantHydrator.VariantSet vs = videoAssetOf.containsKey(id) ? variantOf.get(videoAssetOf.get(id)) : null;
            Media media = media(c, vs, videoAssetOf.get(id), m, own ? p : null, captionsOf);
            media = withRenditions(media, vs, videoAssetOf.get(id), videoRowOf, renditionsOf);
            Sound sound = sound(p, m, who);

            PostCounterEntity ce = countOf.get(id);
            long likes = c.counts() == null ? 0 : c.counts().likes();
            long saves = ce == null || ce.getSaveCount() == null ? 0 : ce.getSaveCount();
            long reposts = repostCount.getOrDefault(id, 0L);
            boolean likesVisible = !m.hideLikeCounts();
            Counts counts = new Counts(likesVisible || own ? likes : 0,
                    c.counts() == null ? 0 : c.counts().comments(), c.counts() == null ? 0 : c.counts().shares(), saves, reposts);

            boolean commentsAllowed = commentsAllowed(m, own, authorId != null && following.contains(authorId));
            // v2: download and remix are real creator permissions (default OFF); the creator may always download their own
            Permissions perms = new Permissions(commentsAllowed, m.shareAllowed(), own || m.downloadAllowed(), m.remixAllowed(),
                    props.getRepost().isEnabled() && !own && m.shareAllowed());

            String folder = c.savedByMe() && viewer != null ? collectionOf(viewer, id) : null;
            String reaction = c.likedByMe() ? reactionOf.getOrDefault(id, "LIKE") : null;
            Viewer v = new Viewer(c.likedByMe(), c.savedByMe(), reposted.contains(id), authorId != null && following.contains(authorId), folder, reaction);
            Social social = social(c.socialContext());
            FeaturedComment fc = (filter == null || viewer == null || authorId == null) ? null : featuredOf.get(id);
            ReelViewerDtos.FeaturedComment featuredDto = fc == null ? null : featuredDto(fc, people);

            RepostedBy rb = null;
            ReelMetaStore.RepostRow rr = repostLine.get(id);
            if (rr != null && !rr.userId().equals(authorId)) {
                ReelMetaStore.Person rp = people.get(rr.userId());
                if (rp != null && rp.active()) rb = new RepostedBy(rp.id(), rp.handle(), sanitizedName(rp.displayName()), rr.createdAt());
            }

            OwnerStatus status = own ? ownerStatus(p, videoAssetOf.get(id), m) : null;
            Instant publishedAt = m.publishedAt();
            RemixOf remixOf = null;
            if (m.remixOfReelId() != null) {
                PostByIdEntity src = remixPost.get(m.remixOfReelId());
                ReelMetaStore.Person sa = m.remixOfAuthorId() == null ? null : people.get(m.remixOfAuthorId());
                boolean available = src != null && "PUBLISHED".equalsIgnoreCase(src.getStatus()) && sa != null && sa.active();
                remixOf = new RemixOf(m.remixOfReelId(), m.remixOfAuthorId(), sa == null || !sa.active() ? null : sa.handle(), available);
            }
            ReelItemExt ext = new ReelItemExt(id, author, publishedAt, m.editedAt() != null ? m.editedAt() : p.getEditedAt(), text, tags, mentionList, sound, media,
                    new CountsVisible(likesVisible, false), v, perms, social, featuredDto, rb, status, remixOf,
                    ak.dev.nibras.app.common.security.ContentAccessPolicy.capabilities(
                            ak.dev.nibras.app.security.SecurityUtils.getCurrentUser().orElse(null), authorId),
                    // edit / delete own posts: the If-Match version, and the owner flag (the server still checks every call)
                    p.getVersion() == null ? 0L : p.getVersion(), own ? Boolean.TRUE : null);
            List<String> capLangs = media.captionTracks() == null ? List.of() : media.captionTracks().stream().map(CaptionTrack::language).toList();
            out.add(c.withViewer(counts, capLangs, c.likedByMe(), c.savedByMe(), ext));
        }
        return out;
    }

    // ── parts ────────────────────────────────────────────────────────────

    /** v2 Data saver: the per-rung list (new pipeline first, else the legacy MP4 ladder). */
    private Media withRenditions(Media media, MediaVariantHydrator.VariantSet vs, UUID asset,
                                 Map<UUID, ak.dev.nibras.app.media.video.VideoRow> videoRowOf,
                                 Map<UUID, List<ak.dev.nibras.app.media.video.RenditionRow>> renditionsOf) {
        try {
            List<ak.dev.nibras.app.media.video.RenditionRow> rows = List.of();
            var s3 = storage == null ? null : storage.getIfAvailable();
            if (asset != null && s3 != null && videoRowOf.containsKey(asset)) {
                rows = renditionsOf.getOrDefault(asset, List.of());
            }
            java.util.function.Function<String, String> url = key -> s3 == null ? null : s3.getPublicUrl(key);
            ReelRenditions.Result r = ReelRenditions.build(rows, vs == null ? null : vs.variants(), url);
            return r.renditions().isEmpty() ? media : media.withRenditions(r.renditions(), r.dataSaverUrl());
        } catch (Exception e) {
            log.debug("[REELS-VIEWER] renditions unavailable for {}: {}", asset, e.getMessage());
            return media;
        }
    }

    private String collectionOf(UUID viewer, UUID reelId) {
        SaveCollectionService sc = collections == null ? null : collections.getIfAvailable();
        return sc == null ? null : sc.collectionOf(viewer, reelId);
    }

    String sanitizedName(String raw) {
        return DisplayNames.sanitize(raw, props.getNames().getDisplayNameMaxGraphemes(), true);
    }

    /** Spec §7.1 "Who can comment": EVERYONE, FOLLOWERS (people who follow the creator) or OFF; the creator always can. */
    static boolean commentsAllowed(ReelMetaStore.Meta m, boolean own, boolean viewerFollowsAuthor) {
        if (m.commentsOff()) return false;
        if ("FOLLOWERS".equalsIgnoreCase(m.commentsPolicy())) return own || viewerFollowsAuthor;
        return true;
    }

    static FollowState followState(UUID viewer, UUID author, Set<UUID> following, Set<UUID> followsViewer) {
        return followState(viewer, author, following, followsViewer, Set.of());
    }

    /** PA-B: {@code REQUESTED} when the viewer has a pending request to this (private) author; wins over FOLLOWS_YOU. */
    static FollowState followState(UUID viewer, UUID author, Set<UUID> following, Set<UUID> followsViewer,
                                   Set<UUID> requested) {
        if (viewer == null || author == null) return FollowState.NONE;
        if (viewer.equals(author)) return FollowState.SELF;
        boolean iFollow = following.contains(author);
        boolean theyFollow = followsViewer.contains(author);
        if (iFollow && theyFollow) return FollowState.MUTUAL;
        if (iFollow) return FollowState.FOLLOWING;
        if (requested != null && requested.contains(author)) return FollowState.REQUESTED;
        if (theyFollow) return FollowState.FOLLOWS_YOU;
        return FollowState.NONE;
    }

    /** PA-B: private accounts and follow requests. Optional (unit tests build this without it). */
    private org.springframework.beans.factory.ObjectProvider<ak.dev.nibras.app.user.privacy.AccountPrivacyService> accountPrivacy;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAccountPrivacy(org.springframework.beans.factory.ObjectProvider<ak.dev.nibras.app.user.privacy.AccountPrivacyService> accountPrivacy) {
        this.accountPrivacy = accountPrivacy;
    }

    static List<String> mentions(String text) {
        if (text == null || text.isEmpty()) return List.of();
        List<String> out = new ArrayList<>();
        Matcher mt = MENTION.matcher(text);
        while (mt.find() && out.size() < 20) {
            String h = mt.group(1).replaceAll("[._-]+$", "");
            if (h.length() >= 2 && !out.contains(h)) out.add(h);
        }
        return out;
    }

    private static String caption(PostByIdEntity p, List<ReelCard> cards, UUID id) {
        if (p != null && p.getTextContent() != null) return p.getTextContent();
        return cards.stream().filter(c -> c.reelId().equals(id)).findFirst().map(ReelCard::text).orElse(null);
    }

    static UUID firstVideoAsset(PostByIdEntity p) {
        if (p == null || p.getMediaIds() == null) return null;
        List<String> types = p.getMediaTypes();
        for (int i = 0; i < p.getMediaIds().size(); i++) {
            String t = types != null && i < types.size() ? types.get(i) : null;
            if (t == null || "VIDEO".equalsIgnoreCase(t)) {
                UUID a = MediaVariantHydrator.parseAssetId(p.getMediaIds().get(i));
                if (a != null) return a;
            }
        }
        return null;
    }

    private Media media(ReelCard c, MediaVariantHydrator.VariantSet vs, UUID asset, ReelMetaStore.Meta m, PostByIdEntity ownPost,
                        Map<UUID, List<VideoCaptionService.CaptionView>> captionsOf) {
        String hls = c.video() == null ? null : c.video().hlsUrl();
        String mp4 = c.video() == null ? null : c.video().url();
        if (mp4 == null && ownPost != null && ownPost.getMediaUrls() != null) {
            // the creator's own reel before it is public: the feed hydrator hides it, the post row still has the file
            List<String> urls = ownPost.getMediaUrls(), types = ownPost.getMediaTypes();
            for (int i = 0; i < urls.size() && mp4 == null; i++) {
                String t = types != null && i < types.size() ? types.get(i) : null;
                if (t == null || "VIDEO".equalsIgnoreCase(t)) mp4 = urls.get(i);
            }
        }
        String poster = m.coverUrl() != null ? m.coverUrl() : c.video() == null ? null : c.video().posterUrl();
        Integer w = vs == null ? null : vs.width();
        Integer h = vs == null ? null : vs.height();
        long durMs = c.video() == null ? 0 : c.video().durationMs();
        if (durMs <= 0 && vs != null && vs.durationMs() != null) durMs = vs.durationMs();
        if (vs != null && hls == null) hls = vs.hlsUrl();
        List<CaptionTrack> tracks = asset == null ? List.of() : captionsOf.getOrDefault(asset, List.of()).stream()
                .map(t -> new CaptionTrack(t.language(), t.label(), t.url())).toList();
        return new Media(hls, mp4, poster, durMs > 0 ? (int) Math.max(1, Math.round(durMs / 1000.0)) : null,
                aspect(w, h), w, h, vs == null ? null : vs.blurhash(), vs == null ? null : vs.thumbhash(), tracks);
    }

    /** "9:16" for portrait phone video, "16:9" landscape, "1:1" square, else "W:H" reduced. */
    static String aspect(Integer w, Integer h) {
        if (w == null || h == null || w <= 0 || h <= 0) return "9:16";
        int g = gcd(w, h);
        int a = w / g, b = h / g;
        double r = (double) w / h;
        if (Math.abs(r - 9.0 / 16) < 0.02) return "9:16";
        if (Math.abs(r - 16.0 / 9) < 0.02) return "16:9";
        if (Math.abs(r - 1.0) < 0.02) return "1:1";
        if (Math.abs(r - 4.0 / 5) < 0.02) return "4:5";
        if (Math.abs(r - 3.0 / 4) < 0.02) return "3:4";
        return a + ":" + b;
    }

    private static int gcd(int a, int b) { return b == 0 ? a : gcd(b, a % b); }

    private Sound sound(PostByIdEntity p, ReelMetaStore.Meta m, ReelMetaStore.Person author) {
        String authorHandle = author == null ? null : author.handle();
        if (m.soundId() != null) {
            CassandraSoundService ss = sounds.getIfAvailable();
            SoundEntity s = null;
            if (ss != null) { try { s = ss.getById(m.soundId()); } catch (Exception ignored) { /* enrichment */ } }
            if (s != null) {
                String by = s.getArtistName() != null && !s.getArtistName().isBlank() ? s.getArtistName() : authorHandle;
                return new Sound(m.soundId(), s.getTitle(), by, true);
            }
        }
        boolean hasTrack = p != null && p.getAudioTrackUrl() != null && !p.getAudioTrackUrl().isBlank();
        String title = p != null && p.getAudioTrackName() != null && !p.getAudioTrackName().isBlank() ? p.getAudioTrackName() : null;
        // a reel without a separate track plays its own audio: "Original sound · @author" (the client localizes)
        return new Sound(m.soundId(), title, authorHandle, hasTrack || title == null);
    }

    private boolean hasActiveStory(UUID author) {
        try {
            Instant now = Instant.now();
            return stories.activeStories(author).stream().anyMatch(s -> s.getExpiresAt() == null || s.getExpiresAt().isAfter(now));
        } catch (Exception e) {
            return false;
        }
    }

    private static Social social(SocialContext sc) {
        if (sc == null || sc.primaryAction() == null) return null;
        String label = switch (sc.primaryAction()) {
            case "LIKED", "REACTED" -> "FRIEND_LIKED";
            case "COMMENTED", "REPLIED", "ANSWERED" -> "FRIEND_COMMENTED";
            case "SHARED" -> "FRIEND_SHARED";
            default -> "FRIEND_" + sc.primaryAction();
        };
        return new Social(label, Math.max(sc.totalActorCount(), sc.actors() == null ? 0 : sc.actors().size()), sc.headline());
    }

    private FeaturedComment featured(UUID viewer, ViewerFilter filter, UUID reelId, UUID authorId) {
        FeaturedCommentService fs = featured.getIfAvailable();
        if (fs == null) return null;
        try {
            List<FeaturedComment> l = fs.select(viewer, filter, reelId, authorId, Map.of(), null);
            return l.isEmpty() ? null : l.get(0);
        } catch (Exception e) {
            return null;
        }
    }

    private ReelViewerDtos.FeaturedComment featuredDto(FeaturedComment fc, Map<UUID, ReelMetaStore.Person> people) {
        if (fc.comment() == null) return null;
        UUID a = fc.comment().authorId();
        ReelMetaStore.Person p = a == null ? null : people.get(a);
        if (p == null && a != null) p = safeMap(() -> meta.people(List.of(a))).get(a);
        if (p != null && !p.active()) return null;
        String text = fc.comment().text();
        if (text != null && text.length() > 160) text = text.substring(0, 160);
        return new ReelViewerDtos.FeaturedComment(fc.comment().commentId(), p == null ? null : p.handle(), text);
    }

    /**
     * What the creator sees on their own reel (spec §8). The workflow's status of the reel's video wins over the post
     * status: an asset still being scanned is PROCESSING, one with a human is UNDER_REVIEW, a rejected one carries its
     * public reason category and whether an appeal is open.
     */
    OwnerStatus ownerStatus(PostByIdEntity p, UUID asset, ReelMetaStore.Meta m) {
        String postStatus = p == null ? null : p.getStatus();
        WorkflowStore ws = workflow.getIfAvailable();
        WorkflowStore.WRow row = null;
        if (ws != null && asset != null) { try { row = ws.find(asset).orElse(null); } catch (Exception ignored) { /* optional */ } }
        if ("REJECTED".equalsIgnoreCase(postStatus) || (row != null && row.status() == WorkflowStatus.REJECTED)) {
            String reason = row != null && row.publicReason() != null ? row.publicReason() : "POLICY";
            boolean canAppeal = row != null && (row.appealStatus() == null || "NONE".equalsIgnoreCase(row.appealStatus()));
            return new OwnerStatus("REJECTED", reason, canAppeal, row == null ? null : asset, null);
        }
        if (row != null && (row.status() == WorkflowStatus.PENDING_SCAN || row.status() == WorkflowStatus.SCANNING
                || row.status() == WorkflowStatus.SCAN_FAILED)) {
            return new OwnerStatus("PROCESSING", null, null, null, null);
        }
        if (row != null && row.status() == WorkflowStatus.REVIEW) return new OwnerStatus("UNDER_REVIEW", null, null, null, null);
        if ("PENDING_REVIEW".equalsIgnoreCase(postStatus)) {
            PostPublicationGate g = gate.getIfAvailable();
            boolean waits = false;
            if (g != null && p != null) { try { waits = g.hasWaits(p.getId()); } catch (Exception ignored) { /* optional */ } }
            return new OwnerStatus(waits ? "PROCESSING" : "UNDER_REVIEW", null, null, null, null);
        }
        if (m.publishedAt() == null && !"PUBLISHED".equalsIgnoreCase(postStatus)) return new OwnerStatus("PROCESSING", null, null, null, null);
        return OwnerStatus.published();
    }

    // ── helpers ──────────────────────────────────────────────────────────

    private static void safe(Runnable r) {
        try { r.run(); } catch (Exception e) { log.debug("[REELS-VIEWER] enrichment step skipped: {}", e.getMessage()); }
    }

    private static <K, V> Map<K, V> safeMap(java.util.function.Supplier<Map<K, V>> s) {
        try { Map<K, V> m = s.get(); return m == null ? Map.of() : m; } catch (Exception e) { return Map.of(); }
    }

    private static <T> Set<T> safeSet(java.util.function.Supplier<Set<T>> s) {
        try { Set<T> m = s.get(); return m == null ? Set.of() : m; } catch (Exception e) { return Set.of(); }
    }
}
