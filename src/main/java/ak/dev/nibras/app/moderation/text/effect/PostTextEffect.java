package ak.dev.nibras.app.moderation.text.effect;

import ak.dev.nibras.app.guest.events.GuestPurge;
import ak.dev.nibras.app.guest.events.GuestVisibilityChangedPublisher;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.service.ModerationSubmission;
import ak.dev.nibras.app.moderation.text.job.RescanEffect;
import ak.dev.nibras.app.moderation.text.job.RescanSource;
import ak.dev.nibras.app.moderation.text.service.TextModerationService;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.post.search.service.PostSearchService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/**
 * The rescan lane and the review/appeal overturn for a POST caption (text moderation v2).
 *
 * <ul>
 *   <li>source: the current caption, place name and sound name of the post, as the same three fields the create path checks;</li>
 *   <li>raise: {@code limit} sets the limited flag (the caption leaves guests, search, share cards, tag pages, previews); {@code hold} puts a PUBLISHED
 *       post back to PENDING_REVIEW; {@code block} or {@code escalate} sets REJECTED. A post that is deleted, removed, archived or already hidden is not
 *       touched. Nothing is ever lowered here;</li>
 *   <li>release: an overturned limit clears the flag; an overturned late hold (no case) puts a PENDING_REVIEW post back to PUBLISHED. Both re-index.</li>
 * </ul>
 */
@Slf4j
@Component
public class PostTextEffect implements RescanSource, RescanEffect {

    private final PostByIdRepository posts;
    private final PostSearchService search;
    private final ObjectProvider<CassandraPostService> postService;
    private final ObjectProvider<GuestVisibilityChangedPublisher> guest;
    private final ObjectProvider<ak.dev.nibras.app.common.tag.service.ContentTagService> contentTags;

    public PostTextEffect(PostByIdRepository posts, PostSearchService search, ObjectProvider<CassandraPostService> postService,
                          ObjectProvider<GuestVisibilityChangedPublisher> guest,
                          ObjectProvider<ak.dev.nibras.app.common.tag.service.ContentTagService> contentTags) {
        this.posts = posts;
        this.search = search;
        this.postService = postService;
        this.guest = guest;
        this.contentTags = contentTags;
    }

    @Override
    public boolean supports(String entityType) {
        return "POST".equals(entityType);
    }

    @Override
    public Optional<Item> load(String entityType, String entityRef) {
        PostByIdEntity p = find(entityRef);
        if (p == null || gone(p) || p.getAuthorId() == null) return Optional.empty();
        return Optional.of(new Item(ModerationSubmission.of(ModeratedEntityType.POST, entityRef, p.getAuthorId())
                .field("body", p.getTextContent())
                .field("location", p.getLocationName())
                .field("audio_track", p.getAudioTrackName()), false));
    }

    @Override
    public void raise(String entityType, String entityRef, TextModerationService.Verdict verdict) {
        PostByIdEntity p = find(entityRef);
        if (p == null || gone(p)) return;
        UUID id = p.getId();
        switch (verdict.action()) {
            case "limit" -> {
                if (Boolean.TRUE.equals(p.getLimited())) return;
                posts.setLimited(id, Boolean.TRUE);
                p.setLimited(Boolean.TRUE);
                afterChange(p, false);
            }
            case "hold" -> {
                if (!"PUBLISHED".equalsIgnoreCase(p.getStatus())) return;
                posts.setStatus(id, "PENDING_REVIEW");
                afterChange(p, true);
            }
            case "block", "escalate" -> {
                if ("REJECTED".equalsIgnoreCase(p.getStatus())) return;
                posts.setStatus(id, "REJECTED");
                afterChange(p, true);
            }
            default -> { /* allow / nudge: nothing to do */ }
        }
    }

    @Override
    public void release(String entityType, String entityRef, String action) {
        PostByIdEntity p = find(entityRef);
        if (p == null || gone(p)) return;
        if (action.equals("limit")) {
            if (!Boolean.TRUE.equals(p.getLimited())) return;
            posts.setLimited(p.getId(), null);
            p.setLimited(null);
        } else {
            if (!"PENDING_REVIEW".equalsIgnoreCase(p.getStatus()) && !"REJECTED".equalsIgnoreCase(p.getStatus())) return;
            posts.setStatus(p.getId(), "PUBLISHED");
            p.setStatus("PUBLISHED");
        }
        afterChange(p, false);
    }

    /**
     * Search, tags and guests follow the new state; best effort, never throws.
     *
     * @param hidden the post is now out of view (held or rejected): it leaves search and tags. Otherwise it is re-indexed (the caption is stripped
     *               by the indexer while it is limited) and, when a release brought a clean PUBLISHED post back, its tags are written again.
     */
    private void afterChange(PostByIdEntity p, boolean hidden) {
        try {
            GuestPurge.post(guest.getIfAvailable(), p.getId());
            if (hidden) {
                search.deleteAsync(p.getId());
                var tags = contentTags.getIfAvailable();
                if (tags != null) tags.untag(p.getId());
                return;
            }
            search.indexAsync(p);
            if (!Boolean.TRUE.equals(p.getLimited()) && "PUBLISHED".equalsIgnoreCase(p.getStatus())) {
                CassandraPostService svc = postService.getIfAvailable();
                if (svc != null) svc.republishEditedText(p, p.getMediaUrls() == null || p.getMediaUrls().isEmpty() ? null : p.getMediaUrls().get(0));
            }
        } catch (RuntimeException e) {
            log.warn("[MODTEXT] a post change could not reach search ({})", e.getClass().getSimpleName());
        }
    }

    private PostByIdEntity find(String ref) {
        try {
            return posts.findById(UUID.fromString(ref)).orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean gone(PostByIdEntity p) {
        String s = p.getStatus() == null ? "" : p.getStatus().toUpperCase();
        return s.equals("DELETED") || s.equals("REMOVED") || s.equals("ARCHIVED");
    }
}
