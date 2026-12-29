package ak.dev.nibras.app.post.story;

import ak.dev.nibras.app.feed.reels.viewer.ReelMetaStore;
import ak.dev.nibras.app.post.cassandra.entity.CloseFriendEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.repository.CloseFriendRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryViewRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraStoryService;
import ak.dev.nibras.app.user.privacy.PrivateAccounts;
import ak.dev.nibras.app.user.repository.UserBlockRepository;
import ak.dev.nibras.app.user.repository.UserFollowRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The read side of story playback (docs/stories/STORY_PLAYBACK.md): the tray, and one person's stories in play order with
 * everything the viewer needs to start at the right place, advance and finish. Reads are batched — the number of Cassandra
 * round trips for a tray depends on how many authors have stories, never on how many people the viewer follows.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StoryPlaybackService {

    private static final int CHUNK = 20;

    private final StoryByAuthorRepository storyRepo;
    private final StorySeenRepository seenRepo;
    private final StoryReactionRepository reactionRepo;
    private final StoryReplyRepository replyRepo;
    private final StoryHiddenFromRepository hiddenRepo;
    private final StoryViewRepository viewRepo;
    private final StoryActiveIndex activeIndex;
    private final StorySocialService social;
    private final StoryTrayCache cache;
    private final StoryPlaybackProperties props;
    private final UserFollowRepository follows;
    private final UserBlockRepository blocks;
    private final CloseFriendRepository closeFriends;
    private final ReelMetaStore people;
    private final CassandraStoryService storyService;
    private final NamedParameterJdbcTemplate jdbc;

    private PrivateAccounts privateAccounts = PrivateAccounts.NONE;
    private StoryReadGate readGate;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setReadGate(@org.springframework.context.annotation.Lazy StoryReadGate readGate) { this.readGate = readGate; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPrivateAccounts(@org.springframework.context.annotation.Lazy PrivateAccounts privateAccounts) {
        if (privateAccounts != null) this.privateAccounts = privateAccounts;
    }

    // ── tray ──────────────────────────────────────────────────────────────

    public StoryDtos.Tray tray(UUID viewer) {
        StoryDtos.Tray cached = cache.get(viewer);
        if (cached != null) return cached;
        StoryDtos.Tray built = buildTray(viewer);
        cache.put(viewer, built);
        return built;
    }

    StoryDtos.Tray buildTray(UUID viewer) {
        Instant now = Instant.now();
        Set<UUID> followed = new HashSet<>(follows.findFollowingIds(viewer));
        Map<UUID, Instant> active = activeIndex.activeAuthors();

        // candidates: followed people with an active story, minus blocked, private-and-hidden and muted
        List<UUID> candidates = new ArrayList<>();
        for (UUID a : active.keySet()) if (!a.equals(viewer) && followed.contains(a)) candidates.add(a);
        if (!candidates.isEmpty()) {
            candidates.removeAll(blocks.findBlockedAmong(viewer, candidates));
            candidates.removeAll(privateAccounts.hiddenFor(viewer, candidates));
            candidates.removeAll(social.mutedAuthors(viewer));
        }
        candidates.sort(Comparator.comparing((UUID a) -> active.get(a), Comparator.nullsLast(Comparator.reverseOrder())));
        if (candidates.size() > props.getTrayMaxAuthors()) candidates = new ArrayList<>(candidates.subList(0, props.getTrayMaxAuthors()));

        // who hides from me / who has me as a close friend: one round trip each for all candidates
        Set<UUID> hidesFromMe = new HashSet<>();
        Set<UUID> closeOwners = new HashSet<>();
        for (List<UUID> chunk : chunks(candidates)) {
            hiddenRepo.amongAuthors(chunk, viewer).forEach(h -> hidesFromMe.add(h.getAuthorId()));
            closeFriends.amongOwners(chunk, viewer).forEach((CloseFriendEntity c) -> closeOwners.add(c.getOwnerId()));
        }
        candidates.removeAll(hidesFromMe);

        List<UUID> toLoad = new ArrayList<>(candidates);
        toLoad.add(viewer);
        Map<UUID, List<StoryByAuthorEntity>> byAuthor = new HashMap<>();
        for (List<UUID> chunk : chunks(toLoad)) {
            for (StoryByAuthorEntity s : storyRepo.activeStoriesForAuthors(chunk)) byAuthor.computeIfAbsent(s.getAuthorId(), k -> new ArrayList<>()).add(s);
        }
        Set<UUID> seen = new HashSet<>(seenRepo.seenIds(viewer));

        Map<UUID, ReelMetaStore.Person> who = people.people(toLoad);
        List<StoryDtos.TrayItem> unseen = new ArrayList<>();
        List<StoryDtos.TrayItem> seenItems = new ArrayList<>();
        for (UUID author : candidates) {
            ReelMetaStore.Person p = who.get(author);
            if (p == null || !p.active()) continue;
            List<StoryByAuthorEntity> visible = new ArrayList<>();
            boolean close = false;
            for (StoryByAuthorEntity s : byAuthor.getOrDefault(author, List.of())) {
                if (!visibleToViewer(s, viewer, followed, closeOwners, now)) continue;
                visible.add(s);
                if ("CLOSE_FRIENDS".equals(s.getVisibility())) close = true;
            }
            if (visible.isEmpty()) continue;
            visible.sort(Comparator.comparing(StoryByAuthorEntity::getCreatedAt));
            int unseenCount = 0;
            UUID firstUnseen = null;
            Instant latest = null;
            for (StoryByAuthorEntity s : visible) {
                if (!seen.contains(s.getStoryId())) { unseenCount++; if (firstUnseen == null) firstUnseen = s.getStoryId(); }
                if (latest == null || s.getCreatedAt().isAfter(latest)) latest = s.getCreatedAt();
            }
            StoryDtos.TrayItem item = new StoryDtos.TrayItem(false, author, p.handle(), p.displayName(), p.avatarUrl(), p.verified(),
                    true, visible.size(), unseenCount, unseenCount > 0, latest, firstUnseen, close,
                    unseenCount > 0 ? "UNSEEN" : "SEEN", null);
            (unseenCount > 0 ? unseen : seenItems).add(item);
        }
        Comparator<StoryDtos.TrayItem> newestFirst = Comparator.comparing(StoryDtos.TrayItem::latestAt, Comparator.nullsLast(Comparator.reverseOrder()));
        unseen.sort(newestFirst);
        seenItems.sort(newestFirst);

        List<StoryDtos.TrayItem> items = new ArrayList<>(1 + unseen.size() + seenItems.size());
        items.add(ownEntry(viewer, byAuthor.getOrDefault(viewer, List.of()), who.get(viewer), now));
        items.addAll(unseen);
        items.addAll(seenItems);
        return new StoryDtos.Tray(now, items);
    }

    private StoryDtos.TrayItem ownEntry(UUID viewer, List<StoryByAuthorEntity> mine, ReelMetaStore.Person p, Instant now) {
        List<StoryByAuthorEntity> live = mine.stream().filter(s -> s.getExpiresAt() == null || s.getExpiresAt().isAfter(now)).toList();
        Instant latest = live.stream().map(StoryByAuthorEntity::getCreatedAt).max(Comparator.naturalOrder()).orElse(null);
        return new StoryDtos.TrayItem(true, viewer, p == null ? null : p.handle(), p == null ? null : p.displayName(),
                p == null ? null : p.avatarUrl(), p != null && p.verified(), !live.isEmpty(), live.size(), 0, false, latest, null, false,
                "SELF", liveProgress(viewer));
    }

    /** The viewer's story publish job that is still working (Create flow), for the progress ring on their own avatar. */
    StoryDtos.LiveProgress liveProgress(UUID user) {
        try {
            List<StoryDtos.LiveProgress> rows = jdbc.query("""
                    SELECT id, kind, state, progress_pct FROM publish_jobs
                     WHERE user_id = :u AND kind = 'STORY'
                       AND state NOT IN ('PUBLISHED','CANCELLED','REJECTED','FAILED_FINAL','DRAFT')
                     ORDER BY created_at DESC LIMIT 1
                    """, new MapSqlParameterSource("u", user),
                    (rs, i) -> new StoryDtos.LiveProgress(rs.getObject("id", UUID.class), rs.getString("kind"), rs.getString("state"),
                            rs.getInt("progress_pct")));
            return rows.isEmpty() ? null : rows.get(0);
        } catch (RuntimeException e) {
            log.debug("[STORY-TRAY] no job progress: {}", e.getMessage());
            return null;
        }
    }

    /** Audience, moderation and expiry for a story the viewer's follow and close-friend sets are already known for. */
    static boolean visibleToViewer(StoryByAuthorEntity s, UUID viewer, Set<UUID> followed, Set<UUID> closeOwners, Instant now) {
        if (s.getExpiresAt() != null && !s.getExpiresAt().isAfter(now)) return false;
        UUID author = s.getAuthorId();
        if (author.equals(viewer)) return true;
        String mod = s.getModerationStatus();
        if (mod != null && !mod.isBlank() && !"APPROVED".equalsIgnoreCase(mod)) return false;
        String v = s.getVisibility();
        if (v == null || "PUBLIC".equals(v)) return true;
        return switch (v) {
            case "FOLLOWERS_ONLY" -> followed.contains(author);
            case "CLOSE_FRIENDS" -> closeOwners.contains(author);
            default -> false;                                           // ONLY_ME and anything unknown
        };
    }

    // ── one person ────────────────────────────────────────────────────────

    public StoryDtos.Playback playback(UUID authorId, UUID viewer) {
        Instant now = Instant.now();
        boolean self = authorId.equals(viewer);
        // suspended / blocked / private-and-not-followed authors read as "no stories", like a person with none
        List<StoryByAuthorEntity> stories = readGate != null && !readGate.authorReadable(authorId, viewer)
                ? new ArrayList<>() : new ArrayList<>(storyService.activeStoriesFor(authorId, viewer));
        stories.removeIf(s -> s.getExpiresAt() != null && !s.getExpiresAt().isAfter(now));
        stories.sort(Comparator.comparing(StoryByAuthorEntity::getCreatedAt));        // play oldest first

        Set<UUID> seen = viewer == null ? Set.of() : new HashSet<>(seenRepo.seenIds(viewer));
        Map<UUID, String> mine = new HashMap<>();
        if (viewer != null && !stories.isEmpty()) {
            reactionRepo.mine(stories.stream().map(StoryByAuthorEntity::getStoryId).toList(), viewer)
                    .forEach(r -> mine.put(r.getStoryId(), r.getReaction()));
        }
        boolean canReplyToAuthor = viewer != null && !self;
        List<StoryDtos.Item> items = new ArrayList<>(stories.size());
        for (StoryByAuthorEntity s : stories) {
            items.add(item(s, viewer, self, seen.contains(s.getStoryId()), mine.get(s.getStoryId()), canReplyToAuthor));
        }

        int firstUnseen = 0;
        if (viewer != null && !self) {
            for (int i = 0; i < items.size(); i++) if (!items.get(i).seen()) { firstUnseen = i; break; }
        }

        UUID next = null;
        UUID prev = null;
        boolean moreUnseen = false;
        if (viewer != null) {
            List<StoryDtos.TrayItem> order = tray(viewer).items().stream().filter(StoryDtos.TrayItem::hasStories).toList();
            int pos = -1;
            for (int i = 0; i < order.size(); i++) if (order.get(i).authorId().equals(authorId)) { pos = i; break; }
            if (pos >= 0) {
                if (pos + 1 < order.size()) next = order.get(pos + 1).authorId();
                if (pos > 0) prev = order.get(pos - 1).authorId();
                for (int i = pos + 1; i < order.size(); i++) if (order.get(i).hasUnseen()) { moreUnseen = true; break; }
            }
        }

        StoryDtos.PreloadHints hints = new StoryDtos.PreloadHints(
                items.stream().skip(Math.min(items.size(), (long) firstUnseen + 1)).limit(2).map(StoryPlaybackService::preload).toList(),
                next == null ? List.of() : nextAuthorPreload(next, viewer, seen));

        ReelMetaStore.Person p = people.people(List.of(authorId)).get(authorId);
        String follow = self ? "SELF" : (viewer != null && follows.isFollowing(viewer, authorId) ? "FOLLOWING" : "NONE");
        StoryDtos.Author author = new StoryDtos.Author(authorId, p == null ? null : p.handle(), p == null ? null : p.displayName(),
                p == null ? null : p.avatarUrl(), p != null && p.verified(), follow);
        return new StoryDtos.Playback(now, author, self, items, firstUnseen, next, prev, moreUnseen, hints);
    }

    private List<StoryDtos.Preload> nextAuthorPreload(UUID next, UUID viewer, Set<UUID> seen) {
        try {
            List<StoryByAuthorEntity> list = new ArrayList<>(storyService.activeStoriesFor(next, viewer));
            list.sort(Comparator.comparing(StoryByAuthorEntity::getCreatedAt));
            int start = 0;
            for (int i = 0; i < list.size(); i++) if (!seen.contains(list.get(i).getStoryId())) { start = i; break; }
            return list.stream().skip(start).limit(2).map(s -> preload(item(s, viewer, false, false, null, false))).toList();
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static StoryDtos.Preload preload(StoryDtos.Item it) {
        StoryDtos.Media m = it.media();
        String url = m == null ? null : (m.hlsUrl() != null ? m.hlsUrl() : m.url());
        return new StoryDtos.Preload(it.id(), it.type(), url, m == null ? null : m.posterUrl());
    }

    StoryDtos.Item item(StoryByAuthorEntity s, UUID viewer, boolean self, boolean seen, String reaction, boolean authorAllowsReplies) {
        String policy = s.getReplyPolicy() == null || s.getReplyPolicy().isBlank() ? "EVERYONE" : s.getReplyPolicy().toUpperCase(Locale.ROOT);
        boolean canReply = viewer != null && !self && authorAllowsReplies && switch (policy) {
            case "OFF" -> false;
            case "FRIENDS" -> follows.isFollowing(s.getAuthorId(), viewer)
                    || closeFriends.find(s.getAuthorId(), viewer).isPresent();
            default -> true;
        };
        String type = typeOf(s);
        Integer duration = durationOf(type, s);
        Map<String, String> variants = s.getVariants() == null ? Map.of() : s.getVariants();
        StoryDtos.Media media = s.getMediaUrl() == null && s.getThumbnailUrl() == null && variants.isEmpty() ? null
                : new StoryDtos.Media(s.getMediaUrl(), variants.get("hls"), s.getThumbnailUrl(), variants, s.getMediaWidth(), s.getMediaHeight(),
                s.getAspectRatio(), s.getBlurhash(), s.getThumbhash(), s.getDominantColor(), Boolean.TRUE.equals(s.getMediaProcessing()));
        String mod = s.getModerationStatus();
        String moderation = mod == null || mod.isBlank() || "APPROVED".equalsIgnoreCase(mod) ? "APPROVED" : "UNDER_REVIEW";
        StoryDtos.Counts counts = self ? counts(s.getStoryId()) : null;
        StoryDtos.Focal focal = s.getFocalX() == null || s.getFocalY() == null ? null : new StoryDtos.Focal(s.getFocalX(), s.getFocalY());
        return new StoryDtos.Item(s.getStoryId(), s.getAuthorId(), type, s.getStoryType(), media, duration, s.getCreatedAt(), s.getExpiresAt(),
                seen, reaction, s.getTextContent(), s.getFitMode(), focal, s.getAltText(), s.getVisibility(),
                "CLOSE_FRIENDS".equals(s.getVisibility()), policy, canReply, !Boolean.FALSE.equals(s.getAllowSave()), moderation, counts);
    }

    StoryDtos.Counts counts(UUID storyId) {
        try {
            return new StoryDtos.Counts(viewRepo.countFor(storyId), reactionRepo.forStory(storyId).size(), replyRepo.forStory(storyId).size());
        } catch (RuntimeException e) {
            return new StoryDtos.Counts(0, 0, 0);
        }
    }

    /** What to render: IMAGE, VIDEO, TEXT or LINKED (a shared post / reel / question / paper card). */
    static String typeOf(StoryByAuthorEntity s) {
        String t = s.getStoryType() == null ? "" : s.getStoryType().toUpperCase(Locale.ROOT);
        if (t.startsWith("LINKED")) return "LINKED";
        return switch (t) {
            case "VIDEO" -> "VIDEO";
            case "IMAGE", "PHOTO" -> "IMAGE";
            case "TEXT" -> "TEXT";
            default -> s.getMediaUrl() == null ? "TEXT" : (s.getMediaUrl().toLowerCase(Locale.ROOT).matches(".*\\.(mp4|mov|m3u8|webm)(\\?.*)?$") ? "VIDEO" : "IMAGE");
        };
    }

    Integer durationOf(String type, StoryByAuthorEntity s) {
        if (!"VIDEO".equals(type)) return props.getImageDurationMs();
        Integer real = s.getMediaDurationMs();
        if (real == null || real <= 0) return null;                    // unknown (still processing): the player uses the media's own length
        return Math.max(props.getVideoMinMs(), Math.min(props.getVideoMaxMs(), real));
    }

    private static List<List<UUID>> chunks(List<UUID> ids) {
        List<List<UUID>> out = new ArrayList<>();
        for (int i = 0; i < ids.size(); i += CHUNK) out.add(ids.subList(i, Math.min(ids.size(), i + CHUNK)));
        return out;
    }
}
