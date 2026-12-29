package ak.dev.nibras.app.moderation.text.effect;

import ak.dev.nibras.app.guest.events.GuestPurge;
import ak.dev.nibras.app.guest.events.GuestVisibilityChangedPublisher;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.service.ModerationSubmission;
import ak.dev.nibras.app.moderation.text.job.RescanEffect;
import ak.dev.nibras.app.moderation.text.job.RescanSource;
import ak.dev.nibras.app.moderation.text.service.TextModerationService;
import ak.dev.nibras.app.post.cassandra.entity.CommentByPostEntity;
import ak.dev.nibras.app.post.cassandra.entity.CommentLookupEntity;
import ak.dev.nibras.app.post.cassandra.entity.ReplyByCommentEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.CommentLookupRepository;
import ak.dev.nibras.app.post.cassandra.repository.ReplyByCommentRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/**
 * The rescan lane and the review/appeal overturn for a post COMMENT or REPLY (text moderation v2).
 *
 * <ul>
 *   <li>source: the current text of the comment or reply (found through {@code comment_lookup});</li>
 *   <li>raise: {@code limit} sets the limited flag on the comment row and its lookup row; {@code hold}, {@code block} and {@code escalate} set the
 *       moderation status {@code IN_REVIEW}, which every reader already treats as "hidden from everyone but the author". A comment that is already
 *       hidden, or deleted, is not touched; nothing is lowered;</li>
 *   <li>release: an overturned limit clears the flag; an overturned late hold (no case) clears {@code IN_REVIEW}.</li>
 * </ul>
 * Live clients are not told: the next load shows the change (comments are not a chat; documented).
 */
@Component
public class CommentTextEffect implements RescanSource, RescanEffect {

    private final CommentLookupRepository lookup;
    private final CommentByPostRepository comments;
    private final ReplyByCommentRepository replies;
    private final ObjectProvider<GuestVisibilityChangedPublisher> guest;

    public CommentTextEffect(CommentLookupRepository lookup, CommentByPostRepository comments, ReplyByCommentRepository replies,
                             ObjectProvider<GuestVisibilityChangedPublisher> guest) {
        this.lookup = lookup;
        this.comments = comments;
        this.replies = replies;
        this.guest = guest;
    }

    @Override
    public boolean supports(String entityType) {
        return "POST_COMMENT".equals(entityType);
    }

    @Override
    public Optional<Item> load(String entityType, String entityRef) {
        CommentLookupEntity meta = meta(entityRef);
        if (meta == null) return Optional.empty();
        boolean reply = Boolean.TRUE.equals(meta.getReply());
        UUID id = meta.getCommentId();
        String text;
        UUID author;
        if (reply) {
            ReplyByCommentEntity r = replies.findRow(meta.getParentId(), meta.getCreatedAt(), id).orElse(null);
            if (r == null || Boolean.TRUE.equals(r.getDeleted())) return Optional.empty();
            text = r.getTextContent();
            author = r.getAuthorId();
        } else {
            CommentByPostEntity c = comments.findRow(meta.getPostId(), meta.getCreatedAt(), id).orElse(null);
            if (c == null || Boolean.TRUE.equals(c.getDeleted())) return Optional.empty();
            text = c.getTextContent();
            author = c.getAuthorId();
        }
        if (author == null) return Optional.empty();
        ModerationSubmission s = ModerationSubmission.of(ModeratedEntityType.POST_COMMENT, entityRef, author)
                .parent(meta.getPostId() == null ? null : meta.getPostId().toString()).field("body", text);
        if (reply) s.asReply();
        return Optional.of(new Item(s, reply));
    }

    @Override
    public void raise(String entityType, String entityRef, TextModerationService.Verdict verdict) {
        CommentLookupEntity meta = meta(entityRef);
        if (meta == null) return;
        switch (verdict.action()) {
            case "limit" -> {
                if (Boolean.TRUE.equals(meta.getLimited())) return;
                writeLimited(meta, Boolean.TRUE);
            }
            case "hold", "block", "escalate" -> {
                String m = meta.getModerationStatus();
                if (m != null && !m.isBlank() && !"APPROVED".equalsIgnoreCase(m)) return;      // already hidden
                writeStatus(meta, "IN_REVIEW");
            }
            default -> {
                return;                                                                         // allow / nudge
            }
        }
        GuestPurge.post(guest.getIfAvailable(), meta.getPostId());
    }

    @Override
    public void release(String entityType, String entityRef, String action) {
        CommentLookupEntity meta = meta(entityRef);
        if (meta == null) return;
        if (action.equals("limit")) {
            if (!Boolean.TRUE.equals(meta.getLimited())) return;
            writeLimited(meta, null);
        } else {
            if (!"IN_REVIEW".equalsIgnoreCase(meta.getModerationStatus())) return;
            writeStatus(meta, null);
        }
        GuestPurge.post(guest.getIfAvailable(), meta.getPostId());
    }

    private void writeLimited(CommentLookupEntity meta, Boolean value) {
        if (Boolean.TRUE.equals(meta.getReply())) replies.setLimited(meta.getParentId(), meta.getCreatedAt(), meta.getCommentId(), value);
        else comments.setLimited(meta.getPostId(), meta.getCreatedAt(), meta.getCommentId(), value);
        lookup.setLimited(meta.getCommentId(), value);
    }

    private void writeStatus(CommentLookupEntity meta, String status) {
        if (Boolean.TRUE.equals(meta.getReply())) replies.setModerationStatus(meta.getParentId(), meta.getCreatedAt(), meta.getCommentId(), status);
        else comments.setModerationStatus(meta.getPostId(), meta.getCreatedAt(), meta.getCommentId(), status);
        lookup.setModerationStatus(meta.getCommentId(), status);
    }

    private CommentLookupEntity meta(String ref) {
        try {
            return lookup.findById(UUID.fromString(ref)).orElse(null);       // a deleted comment is skipped when its row is read
        } catch (RuntimeException e) {
            return null;
        }
    }
}
