package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.chat.dto.response.MediaRefResponse;
import ak.dev.nibras.app.chat.dto.response.MessageResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * BF1: fills {@code state} and {@code viewOnceStatus} on the media of a page of messages with ONE attachment lookup,
 * and drops the addresses of media whose bytes are gone (deleted, taken down, blocked) so a client shows the
 * "File deleted" placeholder instead of a broken image. Legacy references (no {@code attachmentId}) are untouched.
 * Never throws: a failed lookup leaves the page exactly as the mapper built it.
 */
@Slf4j
@Component
public class ChatMediaStateResolver {

    private final ChatAttachmentStore store;
    private final ViewOnceService viewOnce;

    /** BF3: optional so the resolver (and its tests) work without the image pipeline wired. */
    private ChatImageVariants imageVariants;

    public ChatMediaStateResolver(ChatAttachmentStore store, @Lazy ViewOnceService viewOnce) {
        this.store = store; this.viewOnce = viewOnce;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setImageVariants(ChatImageVariants imageVariants) { this.imageVariants = imageVariants; }

    public List<MessageResponse> enrich(List<MessageResponse> page, UUID viewerId) {
        if (page == null || page.isEmpty()) return page;
        Set<UUID> ids = new LinkedHashSet<>();
        for (MessageResponse m : page) {
            if (m.media() == null) continue;
            for (MediaRefResponse r : m.media()) if (r != null && r.attachmentId() != null) ids.add(r.attachmentId());
        }
        if (ids.isEmpty()) return page;
        try {
            List<ChatAttachment> rows = store.findAll(ids);
            Map<UUID, ChatAttachment> byId = new HashMap<>();
            rows.forEach(a -> byId.put(a.id(), a));
            Map<UUID, String> vo = viewOnce.statusFor(viewerId, rows);
            Map<UUID, ChatImageVariants.Optimized> optimized = optimizedFor(rows);
            List<MessageResponse> out = new ArrayList<>(page.size());
            for (MessageResponse m : page) out.add(withMedia(m, enrichMedia(m.media(), byId, vo, optimized)));
            return out;
        } catch (RuntimeException e) {
            log.debug("[CHAT-ATT] media state enrichment skipped: {}", e.toString());
            return page;
        }
    }

    public MessageResponse enrichOne(MessageResponse m, UUID viewerId) {
        if (m == null) return null;
        List<MessageResponse> l = enrich(List.of(m), viewerId);
        return l == null || l.isEmpty() ? m : l.get(0);
    }

    /** Only READY, non-view-once photos that went through the image pipeline (keyed by their media-asset id). */
    private Map<UUID, ChatImageVariants.Optimized> optimizedFor(List<ChatAttachment> rows) {
        if (imageVariants == null) return Map.of();
        Set<UUID> assets = new LinkedHashSet<>();
        for (ChatAttachment a : rows) if (eligibleForVariants(a)) assets.add(a.assetId());
        return assets.isEmpty() ? Map.of() : imageVariants.forAssets(assets);
    }

    static boolean eligibleForVariants(ChatAttachment a) {
        return a != null && a.kind() == AttachmentKind.IMAGE && a.state() == AttachmentState.READY
                && !a.viewOnce() && a.assetId() != null;
    }

    static List<MediaRefResponse> enrichMedia(List<MediaRefResponse> media, Map<UUID, ChatAttachment> byId, Map<UUID, String> vo) {
        return enrichMedia(media, byId, vo, Map.of());
    }

    static List<MediaRefResponse> enrichMedia(List<MediaRefResponse> media, Map<UUID, ChatAttachment> byId, Map<UUID, String> vo,
                                              Map<UUID, ChatImageVariants.Optimized> optimized) {
        if (media == null || media.isEmpty()) return media;
        List<MediaRefResponse> out = new ArrayList<>(media.size());
        for (MediaRefResponse r : media) {
            ChatAttachment a = r == null || r.attachmentId() == null ? null : byId.get(r.attachmentId());
            if (a == null) { out.add(r); continue; }
            String state = a.state().name();
            MediaRefResponse x = r.withState(state, vo.get(a.id()));
            if (a.state() == AttachmentState.DELETED || a.state() == AttachmentState.BLOCKED) x = x.withoutAddresses(state);
            else if (eligibleForVariants(a) && !Boolean.TRUE.equals(x.viewOnce())) {
                ChatImageVariants.Optimized o = optimized.get(a.assetId());
                if (o != null) x = x.withOptimized(o.variants(), o.thumbhash(), o.dominantColor(), o.width(), o.height());
            }
            out.add(x);
        }
        return out;
    }

    static MessageResponse withMedia(MessageResponse m, List<MediaRefResponse> media) {
        if (media == m.media()) return m;
        return new MessageResponse(m.messageId(), m.conversationId(), m.senderId(), m.senderUsername(), m.senderFullName(),
                m.type(), m.body(), media, m.replyToId(), m.replyTo(), m.forwardedFrom(), m.mentions(), m.reactions(),
                m.editedAt(), m.deleted(), m.systemEvent(), m.createdAt(), m.starred(), m.poll(), m.location(),
                m.contact(), m.systemParams());
    }
}
