package ak.dev.nibras.app.guest.report;

import ak.dev.nibras.app.guest.api.GuestCursor;
import ak.dev.nibras.app.guest.api.GuestDtos.PostCard;
import ak.dev.nibras.app.guest.api.GuestNotFoundException;
import ak.dev.nibras.app.guest.api.GuestPublicService;
import ak.dev.nibras.app.guest.api.GuestQueries;
import ak.dev.nibras.app.post.cassandra.entity.CommentByPostEntity;
import ak.dev.nibras.app.post.cassandra.entity.CommentLookupEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.CommentLookupRepository;
import ak.dev.nibras.app.settings.safety.enums.ReportTargetType;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Finds what a public report points at, THROUGH THE GUEST RULES: a post or reel must be guest-visible, a profile must be in {@code guest_users},
 * a comment must be a visible top-level comment of a visible post written by a visible author. Anything else (hidden, missing, malformed)
 * is {@link Optional#empty()}: the endpoint answers the same 202 and stores nothing, so the form cannot be used to probe what exists.
 */
@Component
public class GuestReportTargets {

    public record Target(ReportTargetType type, UUID id) { }

    private final GuestPublicService svc;
    private final GuestQueries q;
    private final CommentLookupRepository lookup;
    private final CommentByPostRepository byPost;

    public GuestReportTargets(GuestPublicService svc, GuestQueries q, CommentLookupRepository lookup, CommentByPostRepository byPost) {
        this.svc = svc;
        this.q = q;
        this.lookup = lookup;
        this.byPost = byPost;
    }

    public Optional<Target> resolve(PublicReportRequest.Kind kind, String rawId) {
        try {
            return switch (kind) {
                case POST, REEL -> {
                    UUID id = GuestCursor.parseUuid(rawId);
                    if (id == null) yield Optional.empty();
                    PostCard c = svc.post(id.toString());
                    if (kind == PublicReportRequest.Kind.REEL && !"reel".equals(c.kind())) yield Optional.empty();
                    yield Optional.of(new Target(ReportTargetType.POST, id));
                }
                case PROFILE -> Optional.of(new Target(ReportTargetType.USER, svc.profileId(rawId)));
                case COMMENT -> comment(rawId);
            };
        } catch (GuestNotFoundException e) {
            return Optional.empty();
        }
    }

    private Optional<Target> comment(String rawId) {
        UUID id = GuestCursor.parseUuid(rawId);
        if (id == null) return Optional.empty();
        CommentLookupEntity meta = lookup.findById(id).orElse(null);
        if (meta == null || meta.getPostId() == null || meta.getAuthorId() == null || meta.getCreatedAt() == null) return Optional.empty();
        if (!Boolean.FALSE.equals(meta.getReply())) return Optional.empty();                   // guests only see top-level comments
        svc.post(meta.getPostId().toString());                                                  // GuestNotFoundException when the post is not visible
        if (!q.authors(List.of(meta.getAuthorId())).containsKey(meta.getAuthorId())) return Optional.empty();
        CommentByPostEntity row = byPost.findRow(meta.getPostId(), meta.getCreatedAt(), id).orElse(null);
        if (row == null || !Boolean.FALSE.equals(row.getDeleted())) return Optional.empty();
        String m = row.getModerationStatus();
        if (m != null && !m.isBlank() && !"APPROVED".equalsIgnoreCase(m)) return Optional.empty();
        if (row.getTextContent() == null || row.getTextContent().isBlank()) return Optional.empty();
        return Optional.of(new Target(ReportTargetType.COMMENT, id));
    }
}
