package ak.dev.nibras.app.chat.service;

import ak.dev.nibras.app.chat.cassandra.entity.MessageByConversationEntity;
import ak.dev.nibras.app.chat.cassandra.entity.MessageByIdEntity;
import ak.dev.nibras.app.chat.cassandra.repository.MessageByConversationRepository;
import ak.dev.nibras.app.chat.cassandra.repository.MessageByIdRepository;
import ak.dev.nibras.app.chat.dto.response.MessagePage;
import ak.dev.nibras.app.chat.dto.response.MessageResponse;
import ak.dev.nibras.app.chat.dto.response.ReactionSummary;
import ak.dev.nibras.app.chat.dto.response.ReplyPreview;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.entity.ConversationMember;
import ak.dev.nibras.app.chat.enums.MessageType;
import ak.dev.nibras.app.chat.mapper.ChatMapper;
import ak.dev.nibras.app.chat.entity.ConversationPin;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.chat.repository.ConversationPinRepository;
import ak.dev.nibras.app.chat.repository.ConversationRepository;
import ak.dev.nibras.app.chat.search.service.ChatSearchService;
import ak.dev.nibras.app.chat.util.ChatBuckets;
import ak.dev.nibras.app.chat.util.ChatModeration;
import ak.dev.nibras.app.chat.util.MessageLinks;
import ak.dev.nibras.app.chat.util.SnowflakeIdGenerator;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.common.messages.ChatMessages;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.ZoneOffset;
import java.util.*;
import java.util.stream.Collectors;

/**
 * The message read path. Every page is a walk over one-partition-per-query
 * Cassandra slices, bounded by the conversation's known bucket range so it never
 * scans blindly. Hydration (senders, reply previews, reaction counts) is bulked.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MessageQueryService {

    /** Per-conversation numbers (change set 034): attached to every hydrated message; catch-up by number. */
    private final ak.dev.nibras.app.chat.seq.ChatSeqStore seqStore;

    /** How many buckets in-conversation search scans back before giving up. */
    private static final int SEARCH_MAX_BUCKETS = 24;   // ~240 days at BUCKET_DAYS=10
    private static final int SEARCH_MAX_SCANNED = 3000;

    private final MessageByConversationRepository messageRepo;
    private final MessageByIdRepository messageByIdRepo;
    private final ConversationRepository conversationRepo;
    private final ConversationMemberRepository memberRepo;
    private final ConversationPinRepository pinRepo;
    private final ak.dev.nibras.app.chat.repository.HiddenMessageRepository hiddenRepo;
    private final ak.dev.nibras.app.chat.repository.MessageStarRepository starRepo;
    private final ReactionService reactionService;
    private final ChatSearchService chatSearch;
    private final ChatMapper mapper;
    private final UserRepository userRepository;
    private final PollService pollService;
    private final ak.dev.nibras.app.chat.cassandra.repository.MediaByConversationRepository mediaGalleryRepo;
    /** BF1: attachment state + view-once status on media (one lookup per page). */
    private final ak.dev.nibras.app.chat.attachments.ChatMediaStateResolver mediaState;

    // ── Page (newest → older, bucket walk) ─────────────────────────────────────

    @Transactional(readOnly = true)
    public MessagePage<MessageResponse> loadPage(UUID conversationId, UUID userId, Long cursor, int limit) {
        Conversation convo = requireConversation(conversationId);
        ConversationMember me = requireReadableMember(conversationId, userId);

        long minBucketTsFloor = historyFloorMillis(convo, me);
        int minBucket = ChatBuckets.bucketForTimestamp(minBucketTsFloor);
        Long floorId = floorMessageId(convo, me);

        int startBucket = (cursor != null)
                ? ChatBuckets.bucketOf(cursor)
                : (convo.getLastMessageId() != null
                    ? ChatBuckets.bucketOf(convo.getLastMessageId())
                    : ChatBuckets.currentBucket());

        List<MessageByConversationEntity> out = new ArrayList<>(limit);
        int bucket = startBucket;
        Long cur = cursor;
        while (out.size() < limit && bucket >= minBucket) {
            int need = limit - out.size();
            List<MessageByConversationEntity> rows = (cur != null)
                    ? messageRepo.pageBefore(conversationId, bucket, cur, need)
                    : messageRepo.firstPage(conversationId, bucket, need);
            for (MessageByConversationEntity r : rows) {
                if (floorId != null && r.getMessageId() < floorId) continue; // hidden pre-join history
                out.add(r);
            }
            bucket--;
            cur = null; // subsequent buckets take the whole window
        }

        boolean hasMore = out.size() >= limit;
        Long nextCursor = out.isEmpty() ? null : out.get(out.size() - 1).getMessageId();
        return new MessagePage<>(hydrate(out, userId), nextCursor, hasMore);
    }

    // ── Gap sync (everything strictly newer than a high-water id) ────────────────

    @Transactional(readOnly = true)
    public List<MessageResponse> sync(UUID conversationId, UUID userId, long afterId, int limit) {
        Conversation convo = requireConversation(conversationId);
        ConversationMember me = requireReadableMember(conversationId, userId);
        // Never return anything the caller has cleared ("deleted for me").
        Long floorId = floorMessageId(convo, me);
        long effectiveAfter = (floorId != null && floorId - 1 > afterId) ? floorId - 1 : afterId;

        int fromBucket = ChatBuckets.bucketOf(effectiveAfter);
        int toBucket = ChatBuckets.currentBucket();
        List<MessageByConversationEntity> out = new ArrayList<>();
        for (int bucket = fromBucket; bucket <= toBucket && out.size() < limit; bucket++) {
            out.addAll(messageRepo.pageAfter(conversationId, bucket, effectiveAfter, limit - out.size()));
        }
        // pageAfter returns DESC within a bucket; present ascending for append.
        out.sort(Comparator.comparingLong(MessageByConversationEntity::getMessageId));
        return hydrate(out, userId);
    }

    // ── Catch-up by number (docs/chat/BRIEF.md §15) ─────────────────────────────────

    /**
     * Everything numbered after {@code afterSeq}, oldest first: new messages, tombstones and system notes. Unlike
     * {@link #sync}, a message held by moderation and released later has a HIGHER number than what the reader has
     * already seen, so it is never skipped. Withheld numbers still advance {@code upToSeq}.
     */
    @Transactional(readOnly = true)
    public ak.dev.nibras.app.chat.dto.response.SeqSyncResponse syncAfterSeq(UUID conversationId, UUID userId,
                                                                           long afterSeq, int limit) {
        Conversation convo = requireConversation(conversationId);
        ConversationMember me = requireReadableMember(conversationId, userId);
        Long floorId = floorMessageId(convo, me);
        var page = seqStore.after(conversationId, afterSeq, limit);
        List<Long> ids = page.entries().stream().map(ak.dev.nibras.app.chat.seq.ChatSeqStore.Entry::messageId).toList();
        List<MessageResponse> items = hydrateByIds(ids, userId,
                m -> conversationId.equals(m.getConversationId()) && (floorId == null || m.getMessageId() >= floorId),
                false, true);
        long upTo = page.entries().isEmpty() ? Math.max(0L, afterSeq)
                : page.entries().get(page.entries().size() - 1).seq();
        return new ak.dev.nibras.app.chat.dto.response.SeqSyncResponse(items, upTo, page.lastSeq(), page.hasMore());
    }

    // ── Single message ───────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public MessageResponse getOne(long messageId, UUID userId) {
        MessageByIdEntity m = messageByIdRepo.findById(messageId)
                .orElseThrow(() -> new ResourceNotFoundException("Message", "id", messageId));
        Conversation convo = requireConversation(m.getConversationId());
        ConversationMember me = requireReadableMember(m.getConversationId(), userId);
        // A message the caller cleared ("delete for me") — conversation- or
        // message-level — is not theirs to open.
        Long floorId = floorMessageId(convo, me);
        if (floorId != null && messageId < floorId) {
            throw new ResourceNotFoundException("Message", "id", messageId);
        }
        if (hiddenRepo.existsByUserIdAndMessageId(userId, messageId)) {
            throw new ResourceNotFoundException("Message", "id", messageId);
        }
        // Held for automated moderation: nobody but its sender may open it. A 404
        // rather than a redacted body, so this endpoint cannot be used to confirm
        // that a specific message exists and is being reviewed.
        if (ChatModeration.hiddenFrom(m.getModerationStatus(), m.getSenderId(), userId)) {
            throw new ResourceNotFoundException("Message", "id", messageId);
        }
        Map<UUID, User> users = loadUsers(Set.of(m.getSenderId()));
        ReplyPreview reply = m.getReplyToId() == null ? null
                : mapper.toReplyPreview(messageByIdRepo.findById(m.getReplyToId()).orElse(null));
        boolean starred = starRepo.findByUserIdAndMessageId(userId, messageId).isPresent();
        ChatMapper.MessageExtras extras = extrasForOne(m, userId);
        return mediaState.enrichOne(mapper.toMessage(m, users, reactionService.detailFor(messageId, userId), reply,
                starred, extras, userId), userId);
    }

    /** Live poll state for one message. */
    private ChatMapper.MessageExtras extrasForOne(MessageByIdEntity m, UUID viewerId) {
        var poll = StringUtils.hasText(m.getPoll()) ? pollService.renderFor(m, viewerId) : null;
        return new ChatMapper.MessageExtras(poll);
    }

    /** Hydrate an explicit list of message ids for the caller (e.g. the starred list) —
     *  drops deleted/system/hidden, flags starred + reactedByMe, and honours each
     *  message's own conversation clear/join floor, preserving the given order. */
    @Transactional(readOnly = true)
    public List<MessageResponse> messagesByIds(List<Long> ids, UUID userId) {
        if (ids == null || ids.isEmpty()) return List.of();
        // The starred list spans conversations, so a single scalar floor is wrong:
        // resolve each message's conversation and apply THAT conversation's own clear
        // ("delete for me") / hidden-history join floor. Mirrors searchAll.
        Map<Long, MessageByIdEntity> byId = messageByIdRepo.findAllByMessageIdIn(ids).stream()
                .collect(Collectors.toMap(MessageByIdEntity::getMessageId, e -> e, (a, b) -> a));
        Set<UUID> convIds = byId.values().stream().map(MessageByIdEntity::getConversationId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        Map<UUID, Conversation> live = convIds.isEmpty() ? Map.of()
                : conversationRepo.findAllById(convIds).stream()
                    .filter(c -> c.getDeletedAt() == null)
                    .collect(Collectors.toMap(Conversation::getId, c -> c));
        Map<UUID, Long> floorByConv = new HashMap<>();
        if (!live.isEmpty()) {
            for (ConversationMember m : memberRepo.findMyMembershipsIn(userId, live.keySet())) {
                Long fl = floorMessageId(live.get(m.getId().getConversationId()), m);
                if (fl != null) floorByConv.put(m.getId().getConversationId(), fl);
            }
        }
        return hydrateByIds(ids, userId, msg -> {
            Conversation c = live.get(msg.getConversationId());
            if (c == null) return false;                     // deleted conversation / not a member
            Long fl = floorByConv.get(msg.getConversationId());
            return fl == null || msg.getMessageId() >= fl;   // honour clear / join floor
        }, true);
    }

    @Transactional(readOnly = true)
    public List<ReactionSummary> reactions(long messageId, UUID userId) {
        MessageByIdEntity m = messageByIdRepo.findById(messageId)
                .orElseThrow(() -> new ResourceNotFoundException("Message", "id", messageId));
        Conversation convo = requireConversation(m.getConversationId());
        ConversationMember me = requireReadableMember(m.getConversationId(), userId);
        Long floorId = floorMessageId(convo, me);
        if (floorId != null && messageId < floorId) {   // cleared or pre-join → not visible
            throw new ResourceNotFoundException("Message", "id", messageId);
        }
        if (hiddenRepo.existsByUserIdAndMessageId(userId, messageId)) {  // "delete for me" → not visible
            throw new ResourceNotFoundException("Message", "id", messageId);
        }
        if (ChatModeration.hiddenFrom(m.getModerationStatus(), m.getSenderId(), userId)) {
            throw new ResourceNotFoundException("Message", "id", messageId);
        }
        return reactionService.detailFor(messageId, userId);
    }

    // ── In-conversation search (bounded recent scan) ───────────────────────────────

    /**
     * In-conversation search. Uses the Elasticsearch index (BM25 + fuzzy) when it
     * has results; falls back to a bounded single-partition Cassandra scan when ES
     * is cold/unavailable so search still works before the index is warm.
     */
    @Transactional(readOnly = true)
    public List<MessageResponse> search(UUID conversationId, UUID userId, String q, int limit) {
        Conversation convo = requireConversation(conversationId);
        ConversationMember me = requireReadableMember(conversationId, userId);
        if (!StringUtils.hasText(q)) return List.of();

        try {
            List<Long> ids = chatSearch.searchMessageIds(List.of(conversationId), q, limit);
            if (!ids.isEmpty()) {
                Long floorId = floorMessageId(convo, me);
                return hydrateByIds(ids, userId, floorId);
            }
        } catch (Exception e) {
            log.debug("[CHAT-SEARCH] ES unavailable, falling back to scan: {}", e.getMessage());
        }
        return scanSearch(convo, me, q, limit);
    }

    /**
     * Cross-conversation search over every conversation the caller can read. The
     * membership scope is enforced inside the ES query. ES-only (no all-conversation
     * scan fallback — that would be unbounded); returns empty if ES is unavailable.
     */
    @Transactional(readOnly = true)
    public List<MessageResponse> searchAll(UUID userId, String q, int limit) {
        if (!StringUtils.hasText(q)) return List.of();
        List<UUID> myConversations = memberRepo.findMyConversationIds(userId);
        if (myConversations.isEmpty()) return List.of();

        List<Long> ids;
        try {
            ids = chatSearch.searchMessageIds(myConversations, q, limit);
        } catch (Exception e) {
            log.debug("[CHAT-SEARCH] cross-conversation ES unavailable: {}", e.getMessage());
            return List.of();
        }
        if (ids.isEmpty()) return List.of();

        // Resolve per-conversation visibility: exclude soft-deleted conversations
        // and, for hidden-history groups, any message sent before I joined. Each
        // conversation has its OWN join floor, so a single scalar floor is wrong here.
        Map<UUID, Conversation> live = conversationRepo.findAllById(myConversations).stream()
                .filter(c -> c.getDeletedAt() == null)
                .collect(Collectors.toMap(Conversation::getId, c -> c));
        if (live.isEmpty()) return List.of();
        Map<UUID, Long> floorByConv = new java.util.HashMap<>();
        for (ConversationMember m : memberRepo.findMyMembershipsIn(userId, live.keySet())) {
            UUID cid = m.getId().getConversationId();
            Long fl = floorMessageId(live.get(cid), m);
            if (fl != null) floorByConv.put(cid, fl);
        }

        return hydrateByIds(ids, userId, msg -> {
            Conversation c = live.get(msg.getConversationId());
            if (c == null) return false;                       // soft-deleted / not a live membership
            Long fl = floorByConv.get(msg.getConversationId());
            return fl == null || msg.getMessageId() >= fl;     // honour this conversation's join floor
        });
    }

    /** Pinned messages of a conversation, newest pin first. Honours the caller's
     *  history/clear floor so a pinned message that is pre-join (hidden-history
     *  group) or cleared ("deleted for me") is not leaked back through this list. */
    @Transactional(readOnly = true)
    public List<MessageResponse> pinnedMessages(UUID conversationId, UUID userId) {
        Conversation convo = requireConversation(conversationId);
        ConversationMember me = requireReadableMember(conversationId, userId);
        Long floorId = floorMessageId(convo, me);
        List<Long> ids = pinRepo.findByConversationIdOrderByPinnedAtDesc(conversationId).stream()
                .filter(ConversationPin::isLive)   // expired pins vanish immediately, the sweeper only tidies the rows
                .map(ConversationPin::getMessageId).toList();
        return hydrateByIds(ids, userId, floorId);
    }

    // ── Gallery tabs by message type (Media / Voice / Files / Links / Locations) ────

    /** Tabs of the chat-info gallery and the message types each one lists (docs/chat/CHAT_GROUPS.md §gallery). */
    private static final Map<String, Set<String>> GALLERY_TYPES = Map.of(
            "media", Set.of("IMAGE", "VIDEO", "GIF", "VIDEO_NOTE"),
            "voice", Set.of("VOICE"),
            "files", Set.of("FILE", "AUDIO", "AUDIO_FILE"),
            "locations", Set.of("LOCATION", "LIVE_LOCATION"));
    private static final int GALLERY_SCAN_CAP = 1_000;

    /**
     * One page of a gallery tab, newest first. A BOUNDED scan of the conversation's time buckets (at most
     * {@value #GALLERY_SCAN_CAP} messages examined per call): {@code nextCursor} always advances past what was
     * examined, so the client keeps paging until {@code hasMore} is false. Honours every read floor (cleared chat,
     * history rule) and never returns deleted or held messages.
     *
     * @param tab media | voice | files | links | locations
     */
    @Transactional(readOnly = true)
    public MessagePage<MessageResponse> galleryByType(UUID conversationId, UUID userId, String tab, Long cursor, int limit) {
        String key = tab == null ? "" : tab.toLowerCase(java.util.Locale.ROOT);
        boolean links = key.equals("links");
        Set<String> types = GALLERY_TYPES.get(key);
        if (!links && types == null) {
            throw new ak.dev.nibras.app.common.exception.BadRequestException("Unknown gallery tab (use media, voice, files, links or locations).");
        }
        Conversation convo = requireConversation(conversationId);
        ConversationMember me = requireReadableMember(conversationId, userId);
        Long floorId = floorMessageId(convo, me);
        int minBucket = ChatBuckets.bucketForTimestamp(historyFloorMillis(convo, me));
        int bucket = cursor != null ? ChatBuckets.bucketOf(cursor)
                : convo.getLastMessageId() != null ? ChatBuckets.bucketOf(convo.getLastMessageId()) : ChatBuckets.currentBucket();
        int max = Math.min(Math.max(1, limit), 50);

        List<MessageByConversationEntity> out = new ArrayList<>(max);
        Long cur = cursor;
        long lastScanned = cursor == null ? Long.MAX_VALUE : cursor;
        int scanned = 0;
        boolean exhausted = false;
        outer:
        while (bucket >= minBucket) {
            List<MessageByConversationEntity> rows = cur != null
                    ? messageRepo.pageBefore(conversationId, bucket, cur, 100)
                    : messageRepo.firstPage(conversationId, bucket, 100);
            for (MessageByConversationEntity r : rows) {
                scanned++;
                lastScanned = r.getMessageId();
                if (floorId != null && r.getMessageId() < floorId) continue;
                if (Boolean.TRUE.equals(r.getDeleted()) || ChatModeration.held(r.getModerationStatus())) continue;
                boolean match = links ? MessageLinks.hasLink(r.getBody())
                        : r.getType() != null && types.contains(r.getType());
                if (match) out.add(r);
                if (out.size() >= max || scanned >= GALLERY_SCAN_CAP) break outer;
            }
            if (rows.size() >= 100) { cur = rows.get(rows.size() - 1).getMessageId(); continue; }   // more in this bucket
            bucket--;
            cur = null;
        }
        if (bucket < minBucket) exhausted = true;
        boolean hasMore = !exhausted;
        return new MessagePage<>(hydrate(out, userId), hasMore ? lastScanned : null, hasMore);
    }

    // ── Shared-media gallery ───────────────────────────────────────────────────────

    /**
     * The conversation's shared media of one kind (IMAGE/VIDEO/VOICE/AUDIO/GIF/
     * STICKER/FILE/LINK), newest first — a single-partition slice of the gallery
     * index, hydrated into full messages (an album message appears once).
     */
    @Transactional(readOnly = true)
    public List<MessageResponse> gallery(UUID conversationId, UUID userId, String kind,
                                         Long beforeMessageId, int limit) {
        Conversation convo = requireConversation(conversationId);
        ConversationMember me = requireReadableMember(conversationId, userId);
        String k = kind == null ? "" : kind.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("IMAGE", "VIDEO", "VOICE", "AUDIO", "GIF", "STICKER", "VIDEO_NOTE",
                    "FILE", "LINK").contains(k)) {
            throw new ak.dev.nibras.app.common.exception.BadRequestException(
                    "kind must be one of IMAGE, VIDEO, VOICE, AUDIO, GIF, STICKER, VIDEO_NOTE, FILE, LINK.");
        }
        // Over-fetch: albums yield several rows per message; we return distinct messages.
        int fetch = Math.min(limit * 3, 300);
        var rows = beforeMessageId != null
                ? mediaGalleryRepo.pageBefore(conversationId, k, beforeMessageId, fetch)
                : mediaGalleryRepo.firstPage(conversationId, k, fetch);
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        for (var row : rows) {
            ids.add(row.getMessageId());
            if (ids.size() >= limit) break;
        }
        return hydrateByIds(List.copyOf(ids), userId, floorMessageId(convo, me));
    }

    private List<MessageResponse> scanSearch(Conversation convo, ConversationMember me, String q, int limit) {
        String needle = q.toLowerCase(Locale.ROOT);

        int minBucket = ChatBuckets.bucketForTimestamp(historyFloorMillis(convo, me));
        Long floorId = floorMessageId(convo, me);
        int startBucket = convo.getLastMessageId() != null
                ? ChatBuckets.bucketOf(convo.getLastMessageId()) : ChatBuckets.currentBucket();

        List<MessageByConversationEntity> matches = new ArrayList<>();
        int scanned = 0, bucketsWalked = 0;
        for (int bucket = startBucket; bucket >= minBucket
                && bucketsWalked < SEARCH_MAX_BUCKETS
                && scanned < SEARCH_MAX_SCANNED
                && matches.size() < limit; bucket--, bucketsWalked++) {
            List<MessageByConversationEntity> rows = messageRepo.firstPage(convo.getId(), bucket, 500);
            for (MessageByConversationEntity r : rows) {
                scanned++;
                if (floorId != null && r.getMessageId() < floorId) continue;
                if (Boolean.TRUE.equals(r.getDeleted())) continue;
                if (MessageType.SYSTEM.name().equals(r.getType())) continue;
                if (r.getBody() != null && r.getBody().toLowerCase(Locale.ROOT).contains(needle)) {
                    matches.add(r);
                    if (matches.size() >= limit) break;
                }
            }
        }
        return hydrate(matches, me.getId().getUserId());
    }

    /** Single-conversation hydration with one history floor (search / pinned). */
    private List<MessageResponse> hydrateByIds(List<Long> ids, UUID viewerId, Long floorId) {
        return hydrateByIds(ids, viewerId, m -> floorId == null || m.getMessageId() >= floorId, false);
    }

    /** Hydrate with a custom visibility predicate; reactions without the viewer flag. */
    private List<MessageResponse> hydrateByIds(List<Long> ids, UUID viewerId,
                                               java.util.function.Predicate<MessageByIdEntity> visible) {
        return hydrateByIds(ids, viewerId, visible, false);
    }

    /**
     * Hydrate a ranked list of message ids, preserving order and dropping deleted,
     * system, hidden, and any message the {@code visible} predicate rejects (used to
     * enforce per-conversation history floors + deleted-conversation exclusion). When
     * {@code viewerReactions} is set, {@code reactedByMe} is populated for the viewer
     * (one extra bulk read) — the starred list promises it.
     */
    private List<MessageResponse> hydrateByIds(List<Long> ids, UUID viewerId,
                                               java.util.function.Predicate<MessageByIdEntity> visible,
                                               boolean viewerReactions) {
        return hydrateByIds(ids, viewerId, visible, viewerReactions, false);
    }

    /** {@code timeline}: keep tombstones and system notes (catch-up shows them; search and pins do not). */
    private List<MessageResponse> hydrateByIds(List<Long> ids, UUID viewerId,
                                               java.util.function.Predicate<MessageByIdEntity> visible,
                                               boolean viewerReactions, boolean timeline) {
        if (ids == null || ids.isEmpty()) return List.of();
        Map<Long, MessageByIdEntity> byId = messageByIdRepo.findAllByMessageIdIn(ids).stream()
                .collect(Collectors.toMap(MessageByIdEntity::getMessageId, e -> e, (a, b) -> a));

        Set<UUID> senderIds = byId.values().stream().map(MessageByIdEntity::getSenderId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        Map<UUID, User> users = loadUsers(senderIds);
        Map<Long, List<ReactionSummary>> reactions = viewerReactions
                ? reactionService.countsFor(ids, viewerId)
                : reactionService.countsFor(ids);

        Set<Long> replyIds = byId.values().stream().map(MessageByIdEntity::getReplyToId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        Map<Long, MessageByIdEntity> replies = replyIds.isEmpty() ? Map.of()
                : messageByIdRepo.findAllByMessageIdIn(replyIds).stream()
                    .collect(Collectors.toMap(MessageByIdEntity::getMessageId, e -> e, (a, b) -> a));

        Set<Long> hidden = new HashSet<>(hiddenRepo.findHiddenAmong(viewerId, ids)); // "deleted for me"
        Set<Long> starred = new HashSet<>(starRepo.findStarredAmong(viewerId, ids));
        // Poll state.
        Map<Long, String> pollJson = new HashMap<>();
        byId.values().forEach(m -> { if (StringUtils.hasText(m.getPoll())) pollJson.put(m.getMessageId(), m.getPoll()); });
        Map<Long, ak.dev.nibras.app.chat.dto.response.PollResponse> polls = pollService.pollsFor(pollJson, viewerId);

        List<MessageResponse> out = new ArrayList<>(ids.size());
        for (Long id : ids) {                       // preserve rank / pin order
            MessageByIdEntity m = byId.get(id);
            if (m == null) continue;
            if (!visible.test(m)) continue;
            if (hidden.contains(id)) continue;       // per-user "delete for me"
            if (!timeline && Boolean.TRUE.equals(m.getDeleted())) continue;
            if (!timeline && MessageType.SYSTEM.name().equals(m.getType())) continue;
            // Held for automated moderation — dropped outright rather than returned
            // blank, so a search hit or a pinned entry can't advertise its existence.
            if (ChatModeration.hiddenFrom(m.getModerationStatus(), m.getSenderId(), viewerId)) continue;
            ReplyPreview reply = m.getReplyToId() == null ? null
                    : mapper.toReplyPreview(replies.get(m.getReplyToId()));
            ChatMapper.MessageExtras extras = new ChatMapper.MessageExtras(polls.get(id));
            out.add(mapper.toMessage(m, users, reactions.getOrDefault(id, List.of()), reply,
                    starred.contains(id), extras, viewerId));
        }
        return withSeqs(mediaState.enrich(out, viewerId));
    }

    // ── hydration ──────────────────────────────────────────────────────────────────

    private List<MessageResponse> hydrate(List<MessageByConversationEntity> rows, UUID viewerId) {
        if (rows.isEmpty()) return List.of();

        Set<UUID> senderIds = rows.stream().map(MessageByConversationEntity::getSenderId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        Map<UUID, User> users = loadUsers(senderIds);

        List<Long> ids = rows.stream().map(MessageByConversationEntity::getMessageId).toList();
        Map<Long, List<ReactionSummary>> reactions = reactionService.countsFor(ids);

        Set<Long> replyIds = rows.stream().map(MessageByConversationEntity::getReplyToId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        Map<Long, MessageByIdEntity> replies = replyIds.isEmpty() ? Map.of()
                : messageByIdRepo.findAllByMessageIdIn(replyIds).stream()
                    .collect(Collectors.toMap(MessageByIdEntity::getMessageId, e -> e));

        Set<Long> hidden = new HashSet<>(hiddenRepo.findHiddenAmong(viewerId, ids)); // "delete for me"
        Set<Long> starred = new HashSet<>(starRepo.findStarredAmong(viewerId, ids));

        Map<Long, String> pollJson = new HashMap<>();
        for (MessageByConversationEntity r : rows) {
            if (StringUtils.hasText(r.getPoll())) pollJson.put(r.getMessageId(), r.getPoll());
        }
        Map<Long, ak.dev.nibras.app.chat.dto.response.PollResponse> polls =
                pollService.pollsFor(pollJson, viewerId);

        List<MessageResponse> out = new ArrayList<>(rows.size());
        for (MessageByConversationEntity r : rows) {
            if (hidden.contains(r.getMessageId())) continue; // per-user hide
            // A message still held for automated moderation is not in this reader's
            // timeline at all unless they wrote it. Dropping the row (rather than
            // blanking it) is safe for pagination: the cursor comes from the raw
            // Cassandra slice, which is computed before hydration.
            if (ChatModeration.hiddenFrom(r.getModerationStatus(), r.getSenderId(), viewerId)) continue;
            ReplyPreview reply = r.getReplyToId() == null ? null
                    : mapper.toReplyPreview(replies.get(r.getReplyToId()));
            ChatMapper.MessageExtras extras = new ChatMapper.MessageExtras(polls.get(r.getMessageId()));
            out.add(mapper.toMessage(r, users, reactions.getOrDefault(r.getMessageId(), List.of()), reply,
                    starred.contains(r.getMessageId()), extras, viewerId));
        }
        return withSeqs(mediaState.enrich(out, viewerId));
    }

    /** Each message with its per-conversation number (one indexed read per page). */
    private List<MessageResponse> withSeqs(List<MessageResponse> list) {
        if (list == null || list.isEmpty()) return list;
        Map<Long, Long> seqs = seqStore.seqsOf(list.stream().map(MessageResponse::messageId).toList());
        if (seqs == null || seqs.isEmpty()) return list;
        List<MessageResponse> out = new ArrayList<>(list.size());
        for (MessageResponse r : list) out.add(r.withSeq(seqs.get(r.messageId())));
        return out;
    }

    private Map<UUID, User> loadUsers(Set<UUID> ids) {
        if (ids == null || ids.isEmpty()) return Map.of();
        return userRepository.findActiveByIdIn(ids).stream()
                .collect(Collectors.toMap(User::getId, u -> u));
    }

    private Conversation requireConversation(UUID conversationId) {
        return conversationRepo.findById(conversationId)
                .filter(c -> c.getDeletedAt() == null)
                .orElseThrow(() -> new ResourceNotFoundException("Conversation", "id", conversationId));
    }

    private ConversationMember requireReadableMember(UUID conversationId, UUID userId) {
        return memberRepo.findMember(conversationId, userId)
                .filter(ConversationMember::canRead)
                .orElseThrow(() -> new ForbiddenException(
                        ChatMessages.NOT_A_MEMBER_MSG, ChatMessages.NOT_A_MEMBER));
    }

    /** Epoch-ms floor of the scan range — never before the conversation existed,
     *  before a hidden-history member joined, or before this member cleared
     *  ("deleted for me") the thread. Raising it shrinks the bucket walk. */
    private long historyFloorMillis(Conversation convo, ConversationMember me) {
        long floor = convo.getCreatedAt() != null
                ? convo.getCreatedAt().toInstant(ZoneOffset.UTC).toEpochMilli()
                : SnowflakeIdGenerator.CUSTOM_EPOCH;
        if (hidesHistory(convo) && me.getJoinedAt() != null) {
            floor = Math.max(floor, me.getJoinedAt().toInstant(ZoneOffset.UTC).toEpochMilli());
        }
        if (me.getClearedBeforeMessageId() > 0) {
            floor = Math.max(floor, SnowflakeIdGenerator.timestampOf(me.getClearedBeforeMessageId()));
        }
        return floor;
    }

    /** The lowest message id this member may see, or {@code null} if unrestricted.
     *  Combines the hidden-history join floor with the per-user clear point
     *  ("clear chat" / "delete for me" — messages must be strictly newer than the
     *  cleared id). Package-visible and static so WRITE paths that re-publish a
     *  read (MessageService.forward) can apply the identical floor. */
    static Long floorMessageId(Conversation convo, ConversationMember me) {
        Long floor = null;
        if (hidesHistory(convo) && me.getJoinedAt() != null) {
            long joinMs = me.getJoinedAt().toInstant(ZoneOffset.UTC).toEpochMilli();
            floor = (joinMs - SnowflakeIdGenerator.CUSTOM_EPOCH) << 22;
        }
        if (me.getClearedBeforeMessageId() > 0) {
            long clearedFloor = me.getClearedBeforeMessageId() + 1; // strictly-after the cleared id
            floor = (floor == null) ? clearedFloor : Math.max(floor, clearedFloor);
        }
        // Group history rule (OFF / LAST_50 stamped at join time) — see GroupGovernanceService.
        if (me.getHistoryFromMessageId() > 0) {
            floor = (floor == null) ? me.getHistoryFromMessageId() : Math.max(floor, me.getHistoryFromMessageId());
        }
        return floor;
    }

    private static boolean hidesHistory(Conversation convo) {
        // v2 groups carry an explicit historyMode and stamp each member's floor at join time
        // (conversation_members.history_from_message_id); only legacy groups fall back to the join-time rule.
        return convo.isGroup() && convo.getGroupSettings() != null
                && convo.getGroupSettings().getHistoryMode() == null
                && !convo.getGroupSettings().isHistoryVisibleToNewMembers();
    }
}
