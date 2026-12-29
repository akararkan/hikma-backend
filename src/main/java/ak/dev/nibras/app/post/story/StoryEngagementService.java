package ak.dev.nibras.app.post.story;

import ak.dev.nibras.app.chat.dto.request.SendMessageRequest;
import ak.dev.nibras.app.chat.dto.response.ConversationResponse;
import ak.dev.nibras.app.chat.dto.response.MessageResponse;
import ak.dev.nibras.app.chat.enums.MessageType;
import ak.dev.nibras.app.chat.service.ConversationService;
import ak.dev.nibras.app.chat.service.MessageService;
import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.feed.reels.viewer.ReelMetaStore;
import ak.dev.nibras.app.post.cassandra.entity.StoryByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryLookupEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryViewEntity;
import ak.dev.nibras.app.post.cassandra.repository.CloseFriendRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryLookupRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryViewRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraStoryService;
import ak.dev.nibras.app.post.realtime.StoryRealtimeEvent;
import ak.dev.nibras.app.post.realtime.StoryRealtimeEventType;
import ak.dev.nibras.app.post.realtime.StoryRealtimePublisher;
import ak.dev.nibras.app.user.repository.UserBlockRepository;
import ak.dev.nibras.app.user.repository.UserFollowRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.cassandra.core.CassandraOperations;
import org.springframework.data.cassandra.core.InsertOptions;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Reactions, replies and the owner's tools (docs/stories/STORY_PLAYBACK.md §6, §7). A reply or a reaction is delivered to the
 * author as a direct message that ends with the marker {@code /stories/{authorId}/{storyId}} so clients can draw a story card.
 */
@Slf4j
@Service
public class StoryEngagementService {

    public static final Set<String> REACTIONS = Set.of("HEART", "LAUGH", "WOW", "SAD", "CLAP", "FIRE");
    private static final Map<String, String> SYMBOL = Map.of("HEART", "❤️", "LAUGH", "😂", "WOW", "😮",
            "SAD", "😢", "CLAP", "👏", "FIRE", "🔥");
    private static final Set<String> POLICIES = Set.of("EVERYONE", "FRIENDS", "OFF");
    private static final Set<String> AUDIENCES = Set.of("PUBLIC", "FOLLOWERS_ONLY", "CLOSE_FRIENDS", "ONLY_ME");

    private final StoryLookupRepository lookup;
    private final StoryReactionRepository reactions;
    private final StoryReplyRepository replies;
    private final StoryViewRepository views;
    private final CassandraOperations ops;
    private final CassandraStoryService storyService;
    private final StoryPlaybackService playback;
    private final UserFollowRepository follows;
    private final UserBlockRepository blocks;
    private final CloseFriendRepository closeFriends;
    private final ReelMetaStore people;
    private final RateLimiter rateLimiter;
    private final StoryRealtimePublisher realtime;
    private final ConversationService conversations;
    private final MessageService messages;

    public StoryEngagementService(StoryLookupRepository lookup, StoryReactionRepository reactions,
                                  StoryReplyRepository replies, StoryViewRepository views, CassandraOperations ops,
                                  CassandraStoryService storyService, StoryPlaybackService playback, UserFollowRepository follows,
                                  UserBlockRepository blocks, CloseFriendRepository closeFriends, ReelMetaStore people,
                                  RateLimiter rateLimiter, StoryRealtimePublisher realtime,
                                  @Lazy ConversationService conversations, @Lazy MessageService messages) {
        this.lookup = lookup; this.reactions = reactions; this.replies = replies; this.views = views; this.ops = ops;
        this.storyService = storyService; this.playback = playback; this.follows = follows; this.blocks = blocks;
        this.closeFriends = closeFriends; this.people = people; this.rateLimiter = rateLimiter; this.realtime = realtime;
        this.conversations = conversations; this.messages = messages;
    }

    // ── reactions ─────────────────────────────────────────────────────────

    public StoryDtos.ReactionResult react(UUID viewer, UUID storyId, String reaction) {
        String name = reaction == null ? "" : reaction.trim().toUpperCase(Locale.ROOT);
        if (!REACTIONS.contains(name)) throw new BadRequestException("Unknown reaction.", "STORY_REACTION_UNKNOWN");
        rateLimiter.checkReaction(viewer);
        StoryLookupEntity meta = mayInteract(viewer, storyId);
        Instant now = Instant.now();
        String before = reactions.mine(List.of(storyId), viewer).stream().map(StoryReaction::getReaction).findFirst().orElse(null);
        ops.insert(StoryReaction.builder().storyId(storyId).userId(viewer).reaction(name).reactedAt(now).build(),
                InsertOptions.builder().ttl(StorySeenService.remaining(meta.getExpiresAt(), now) + 3_600).build());
        if (!name.equals(before)) {
            publish(StoryRealtimeEventType.STORY_REACTED, storyId, viewer, SYMBOL.get(name), null);
            try {
                sendDm(viewer, meta.getAuthorId(), storyId, SYMBOL.get(name), nonce("react", storyId, viewer, name));
            } catch (RuntimeException e) {
                log.debug("[STORY] reaction saved, the chat notice was not sent: {}", e.getMessage());
            }
        }
        return new StoryDtos.ReactionResult(storyId, name, breakdown(storyId));
    }

    public void unreact(UUID viewer, UUID storyId) {
        StoryLookupEntity meta = lookup.findById(storyId).orElse(null);
        if (meta == null) return;
        reactions.remove(storyId, viewer);
        publish(StoryRealtimeEventType.STORY_UNREACTED, storyId, viewer, null, null);
    }

    Map<String, Long> breakdown(UUID storyId) {
        return reactions.forStory(storyId).stream().collect(Collectors.groupingBy(StoryReaction::getReaction, LinkedHashMap::new, Collectors.counting()));
    }

    // ── replies ───────────────────────────────────────────────────────────

    public StoryDtos.ReplyResult reply(UUID viewer, UUID storyId, String text, String clientNonce) {
        String body = text == null ? "" : text.strip();
        if (body.isEmpty()) throw new BadRequestException("Write something to send.", "STORY_REPLY_EMPTY");
        if (body.length() > 1_000) throw new BadRequestException("A reply can be at most 1,000 characters.", "STORY_REPLY_TOO_LONG");
        rateLimiter.check("story-reply", viewer, 20, Duration.ofMinutes(1));
        StoryLookupEntity meta = mayInteract(viewer, storyId);
        String n = clientNonce == null || clientNonce.isBlank() ? nonce("reply", storyId, viewer, body)
                : (clientNonce.length() > 60 ? clientNonce.substring(0, 60) : clientNonce);
        UUID[] conv = new UUID[1];
        long messageId = sendDm(viewer, meta.getAuthorId(), storyId, body, "sr-" + n, conv);
        Instant now = Instant.now();
        ops.insert(StoryReply.builder().storyId(storyId).repliedAt(now).userId(viewer).messageId(messageId).build(),
                InsertOptions.builder().ttl(StorySeenService.remaining(meta.getExpiresAt(), now) + 3_600).build());
        publish(StoryRealtimeEventType.STORY_REPLIED, storyId, viewer, null, body.length() > 80 ? body.substring(0, 80) : body);
        return new StoryDtos.ReplyResult(conv[0], messageId);
    }

    private long sendDm(UUID viewer, UUID author, UUID storyId, String text, String nonce) {
        return sendDm(viewer, author, storyId, text, nonce, new UUID[1]);
    }

    private long sendDm(UUID viewer, UUID author, UUID storyId, String text, String nonce, UUID[] convOut) {
        ConversationResponse c = conversations.createDirect(viewer, author);
        convOut[0] = c.id();
        SendMessageRequest r = new SendMessageRequest();
        r.setClientNonce(nonce.length() > 64 ? nonce.substring(0, 64) : nonce);
        r.setType(MessageType.TEXT);
        r.setBody(text + "\n/stories/" + author + "/" + storyId);
        MessageResponse m = messages.send(c.id(), viewer, r);
        return m.messageId();
    }

    /** Visible, not your own, not blocked and allowed by the story's reply policy; returns the story's lookup row. */
    StoryLookupEntity mayInteract(UUID viewer, UUID storyId) {
        StoryLookupEntity meta = lookup.findById(storyId).orElse(null);
        if (meta == null || meta.getAuthorId() == null || !storyService.canViewStory(storyId, viewer)) {
            throw new ResourceNotFoundException("Story", "id", storyId);
        }
        UUID author = meta.getAuthorId();
        if (author.equals(viewer)) throw new BadRequestException("You can't reply to your own story.", "STORY_OWN_REPLY");
        if (!blocks.findBlockedAmong(viewer, List.of(author)).isEmpty()) {
            throw new ForbiddenException("You can't reply to this story.", "STORY_REPLY_NOT_ALLOWED");
        }
        String policy = meta.getReplyPolicy() == null ? "EVERYONE" : meta.getReplyPolicy().toUpperCase(Locale.ROOT);
        boolean ok = switch (policy) {
            case "OFF" -> false;
            case "FRIENDS" -> follows.isFollowing(author, viewer) || closeFriends.find(author, viewer).isPresent();
            default -> true;
        };
        if (!ok) throw new ForbiddenException("Replies are limited on this story.", "STORY_REPLY_NOT_ALLOWED");
        return meta;
    }

    // ── owner tools ───────────────────────────────────────────────────────

    public StoryDtos.Viewers viewers(UUID owner, UUID storyId, int limit, Long cursorMillis, String q) {
        StoryLookupEntity meta = ownerMeta(owner, storyId);
        int page = Math.max(1, Math.min(100, limit));
        boolean search = q != null && !q.isBlank();
        int fetch = search ? 500 : page + 1;
        List<StoryViewEntity> rows = cursorMillis == null ? views.recent(storyId, fetch)
                : views.before(storyId, Instant.ofEpochMilli(cursorMillis), fetch);
        Map<UUID, ReelMetaStore.Person> who = people.people(rows.stream().map(StoryViewEntity::getViewerId).toList());
        Map<UUID, String> react = new java.util.HashMap<>();
        reactions.forStory(storyId).forEach(r -> react.put(r.getUserId(), r.getReaction()));
        Set<UUID> replied = replies.forStory(storyId).stream().map(StoryReply::getUserId).collect(Collectors.toSet());
        String needle = search ? q.trim().toLowerCase(Locale.ROOT) : null;

        List<StoryDtos.Viewer> items = new ArrayList<>();
        Instant lastShown = null;
        boolean more = false;
        for (StoryViewEntity v : rows) {
            ReelMetaStore.Person p = who.get(v.getViewerId());
            if (needle != null) {
                String hay = ((p == null ? "" : String.valueOf(p.handle())) + " " + (p == null ? "" : String.valueOf(p.displayName()))).toLowerCase(Locale.ROOT);
                if (!hay.contains(needle)) continue;
            }
            if (items.size() == page) { more = true; break; }
            items.add(new StoryDtos.Viewer(v.getViewerId(), p == null ? null : p.handle(), p == null ? null : p.displayName(),
                    p == null ? null : p.avatarUrl(), v.getViewedAt(), react.get(v.getViewerId()), replied.contains(v.getViewerId())));
            lastShown = v.getViewedAt();
        }
        String next = more && lastShown != null ? String.valueOf(lastShown.toEpochMilli()) : null;
        return new StoryDtos.Viewers(views.countFor(storyId), items, next);
    }

    public StoryDtos.Insights insights(UUID owner, UUID storyId) {
        StoryLookupEntity meta = ownerMeta(owner, storyId);
        Map<String, Long> by = breakdown(storyId);
        long total = by.values().stream().mapToLong(Long::longValue).sum();
        return new StoryDtos.Insights(views.countFor(storyId), total, by, replies.forStory(storyId).size(), meta.getExpiresAt());
    }

    /** Changes the audience, the reply policy or the save flag of a published story; the story keeps its original lifetime. */
    public StoryDtos.Item patch(UUID owner, UUID storyId, StoryDtos.PatchRequest req) {
        StoryLookupEntity meta = ownerMeta(owner, storyId);
        String vis = req.visibility() == null ? null : req.visibility().trim().toUpperCase(Locale.ROOT);
        String pol = req.replyPolicy() == null ? null : req.replyPolicy().trim().toUpperCase(Locale.ROOT);
        if (vis != null && !AUDIENCES.contains(vis)) throw new BadRequestException("Unknown audience.", "STORY_AUDIENCE_UNKNOWN");
        if (pol != null && !POLICIES.contains(pol)) throw new BadRequestException("Unknown reply setting.", "STORY_REPLY_POLICY_UNKNOWN");
        if (vis == null && pol == null && req.allowSave() == null) throw new BadRequestException("Nothing to change.", "STORY_PATCH_EMPTY");

        int ttl = StorySeenService.remaining(meta.getExpiresAt(), Instant.now());
        List<String> sets = new ArrayList<>();
        List<Object> vals = new ArrayList<>();
        if (vis != null) { sets.add("visibility = ?"); vals.add(vis); }
        if (pol != null) { sets.add("reply_policy = ?"); vals.add(pol); }
        if (req.allowSave() != null) { sets.add("allow_save = ?"); vals.add(req.allowSave()); }
        String set = String.join(", ", sets);

        List<Object> byAuthor = new ArrayList<>();
        byAuthor.add(ttl); byAuthor.addAll(vals); byAuthor.add(owner); byAuthor.add(meta.getCreatedAt()); byAuthor.add(storyId);
        ops.getCqlOperations().execute("UPDATE stories_by_author USING TTL ? SET " + set + " WHERE author_id = ? AND created_at = ? AND story_id = ?",
                byAuthor.toArray());
        List<Object> byId = new ArrayList<>();
        byId.add(ttl); byId.addAll(vals); byId.add(storyId);
        ops.getCqlOperations().execute("UPDATE story_lookup USING TTL ? SET " + set + " WHERE story_id = ?", byId.toArray());

        StoryByAuthorEntity row = storyService.activeStoriesFor(owner, owner).stream()
                .filter(s -> storyId.equals(s.getStoryId())).findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Story", "id", storyId));
        return playback.item(row, owner, true, false, null, false);
    }

    private StoryLookupEntity ownerMeta(UUID owner, UUID storyId) {
        StoryLookupEntity meta = lookup.findById(storyId).orElseThrow(() -> new ResourceNotFoundException("Story", "id", storyId));
        if (owner == null || !owner.equals(meta.getAuthorId())) {
            throw new ForbiddenException("Only the author can do this.", "STORY_OWNER_ONLY");
        }
        return meta;
    }

    // ── helpers ───────────────────────────────────────────────────────────

    private void publish(StoryRealtimeEventType type, UUID storyId, UUID actor, String emoji, String text) {
        try {
            realtime.publish(storyId, StoryRealtimeEvent.builder().eventType(type).storyId(storyId).actorId(actor)
                    .reactionEmoji(emoji).replyText(text).build());
        } catch (RuntimeException e) {
            log.debug("[STORY] realtime skipped: {}", e.getMessage());
        }
    }

    static String nonce(String kind, UUID story, UUID viewer, String value) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest((kind + '|' + story + '|' + viewer + '|' + value).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d).substring(0, 40);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
