package ak.dev.nibras.app.create.job;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.create.job.PublishJobDtos.ChatSpec;
import ak.dev.nibras.app.create.job.PublishJobDtos.HighlightSpec;
import ak.dev.nibras.app.create.job.PublishJobDtos.PostSpec;
import ak.dev.nibras.app.create.job.PublishJobDtos.StorySpec;
import ak.dev.nibras.app.create.job.PublishJobModel.ItemRow;
import ak.dev.nibras.app.create.job.PublishJobModel.JobRow;
import ak.dev.nibras.app.create.layout.LayoutService;
import ak.dev.nibras.app.create.layout.PostLayout;
import ak.dev.nibras.app.create.layout.PostLayoutStore;
import ak.dev.nibras.app.create.postsettings.PostSettingsService;
import ak.dev.nibras.app.create.settings.CreatePreferencesService;
import ak.dev.nibras.app.moderation.workflow.PostPublicationGate;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.service.CassandraHighlightService;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.post.cassandra.service.CassandraStoryService;
import ak.dev.nibras.app.post.cassandra.service.PostMediaResolver;
import ak.dev.nibras.app.post.dto.PostLayoutDto;
import ak.dev.nibras.app.post.enums.StoryLifetime;
import ak.dev.nibras.app.user.service.UserProfileService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Creates the thing a job publishes — a post, reel, story, highlight, avatar or cover — through the EXISTING services, so tags,
 * search indexing, the feed, sounds and the moderation gate all run exactly as for a normal create. Fail closed: a post that is
 * not approved yet comes back {@code PENDING_REVIEW} and the job waits in MODERATION_PENDING; nothing is made public here.
 */
@Slf4j
@Component
public class PublishTargets {

    /** What the job should do next after looking at its target. */
    public enum TargetState { PUBLISHED, PENDING_REVIEW, REJECTED, GONE }

    public record Created(String kind, UUID id, TargetState state) { }

    private final CassandraPostService posts;
    private final CassandraStoryService stories;
    private final CassandraHighlightService highlights;
    private final PostMediaResolver resolver;
    private final LayoutService layouts;
    private final PostLayoutStore layoutStore;
    private final PostPublicationGate gate;
    private final UserProfileService profiles;
    private final ObjectProvider<ak.dev.nibras.app.chat.attachments.ChatAttachmentStore> chatAttachments;
    private final ObjectMapper json;
    /** The creator's per-post choices (comments off, hide like count, allow download); absent in unit tests. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PostSettingsService postSettings;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private CreatePreferencesService preferences;
    /** Asset moderation state, to tell a held avatar/cover from a refused one; absent when the safety layer is off. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.moderation.safety.MediaModerationStore moderationStore;

    /**
     * The id a job's post, reel, story or highlight is created with. It comes from the job id alone, so a retry after a crash
     * between the Cassandra write and the job save finds the thing it already made instead of creating a second one.
     */
    static UUID targetIdOf(JobRow job) {
        return UUID.nameUUIDFromBytes(("publish-job-target:" + job.id()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public PublishTargets(CassandraPostService posts, CassandraStoryService stories, CassandraHighlightService highlights,
                          PostMediaResolver resolver, LayoutService layouts, PostLayoutStore layoutStore,
                          PostPublicationGate gate, UserProfileService profiles,
                          ObjectProvider<ak.dev.nibras.app.chat.attachments.ChatAttachmentStore> chatAttachments,
                          ObjectMapper json) {
        this.posts = posts; this.stories = stories; this.highlights = highlights; this.resolver = resolver; this.layouts = layouts;
        this.layoutStore = layoutStore; this.gate = gate; this.profiles = profiles; this.chatAttachments = chatAttachments;
        this.json = json;
    }

    // ── create ────────────────────────────────────────────────────────────────

    public Created create(JobRow job, List<ItemRow> items) {
        UUID user = job.userId();
        return switch (job.kind()) {
            case "POST", "REEL" -> createPost(job, items, user);
            case "STORY" -> createStory(job, items, user);
            case "HIGHLIGHT" -> createHighlight(job, user);
            case "AVATAR", "COVER" -> applyProfileImage(job, items, user);
            case "CHAT_ATTACHMENT" -> trackChat(job);
            default -> throw new BadRequestException("Unknown kind " + job.kind(), "INVALID_KIND");
        };
    }

    private Created createPost(JobRow job, List<ItemRow> items, UUID user) {
        PostSpec spec = payload(job, "post", PostSpec.class);
        boolean reel = "REEL".equals(job.kind());
        List<String> ids = items.stream().map(i -> i.assetId().toString()).toList();
        PostMediaResolver.Resolved resolved = ids.isEmpty() ? null : resolver.resolve(user, ids);

        String postType = spec != null && spec.postType() != null && !spec.postType().isBlank()
                ? spec.postType().trim().toUpperCase(Locale.ROOT)
                : reel ? "REEL" : (ids.isEmpty() ? "TEXT" : "EMBEDDED");
        if (reel) postType = "REEL";

        CassandraPostService.CreatePostCommand cmd = new CassandraPostService.CreatePostCommand(
                user, postType,
                spec != null && spec.visibility() != null ? spec.visibility() : "PUBLIC",
                spec == null ? null : spec.text(),
                null, spec == null ? null : spec.audioTrackName(),
                spec == null ? null : spec.locationName(),
                spec == null ? null : spec.locationLat(), spec == null ? null : spec.locationLng(),
                null, null,
                resolved == null ? null : resolved.urls(), resolved == null ? null : resolved.types(),
                resolved == null ? null : resolved.ids(), resolved == null ? null : resolved.thumbnailUrl(),
                spec == null ? null : spec.soundId(), spec == null ? null : spec.topicId());
        PostByIdEntity post = posts.createPost(cmd, targetIdOf(job));
        applySettings(post, spec, user, reel);

        // the layout is stored with the post (server-resolved frameRatio from the REAL sizes), a targeted write
        if (!items.isEmpty()) {
            try {
                PostLayoutDto layout = resolveLayout(job, items);
                List<PostLayout.ItemLayout> il = new ArrayList<>();
                for (ItemRow i : items) il.add(new PostLayout.ItemLayout(i.fitMode(), i.focalX(), i.focalY(), i.altText()));
                layoutStore.write(post.getId(), PostLayout.toJson(layout, il));
            } catch (RuntimeException e) {
                log.warn("[CREATE] layout of post {} not stored: {}", post.getId(), e.getMessage());
            }
        }
        return new Created(reel ? "REEL" : "POST", post.getId(), postState(post));
    }

    /** Layout from the job's requested mode / frame mode and the REAL item sizes. */
    PostLayoutDto resolveLayout(JobRow job, List<ItemRow> items) {
        LayoutRequest lr = layoutRequest(job);
        List<LayoutService.Candidate> c = items.stream()
                .map(i -> new LayoutService.Candidate(i.mediaKind(), i.width() == null ? 0 : i.width(),
                        i.height() == null ? 0 : i.height(), i.durationMs(), i.fitMode()))
                .toList();
        return layouts.resolve(c, lr.mode(), lr.frameMode(), 1);
    }

    /** Stores the creator's choices; "allow download" falls back to the creator's saved default when the job did not say. */
    private void applySettings(PostByIdEntity post, PostSpec spec, UUID user, boolean reel) {
        if (postSettings == null) return;
        Boolean download = spec == null ? null : spec.allowDownload();
        if (download == null && preferences != null) {
            try { download = preferences.get(user).allowDownloadDefault() ? Boolean.TRUE : null; }
            catch (RuntimeException ignored) { /* no saved default: downloads stay off */ }
        }
        Boolean comments = spec == null ? null : spec.commentsOff();
        Boolean hide = spec == null ? null : spec.hideLikeCount();
        if (comments == null && hide == null && download == null) return;
        try {
            postSettings.apply(post.getId(), user, reel, comments, hide, download);
        } catch (RuntimeException e) {
            log.warn("[CREATE] settings of post {} not stored: {}", post.getId(), e.getMessage());
        }
    }

    record LayoutRequest(String mode, String frameMode) { }

    LayoutRequest layoutRequest(JobRow job) {
        try {
            if (job.layoutJson() == null) return new LayoutRequest(null, null);
            var n = json.readTree(job.layoutJson());
            return new LayoutRequest(n.hasNonNull("mode") ? n.get("mode").asText() : null,
                    n.hasNonNull("frameMode") ? n.get("frameMode").asText() : null);
        } catch (Exception e) {
            return new LayoutRequest(null, null);
        }
    }

    private Created createStory(JobRow job, List<ItemRow> items, UUID user) {
        StorySpec spec = payload(job, "story", StorySpec.class);
        String text = spec == null ? null : spec.textContent();
        StoryLifetime life = StoryLifetime.fromHours(spec == null ? null : spec.lifetimeHours());
        String visibility = spec != null && spec.visibility() != null ? spec.visibility() : "PUBLIC";
        StoryByAuthorEntity story;
        if (items.isEmpty()) {
            story = stories.createStory(user, "TEXT", visibility, null, null, text, life, null, null, null, null, null, targetIdOf(job));
        } else {
            ItemRow it = items.get(0);
            PostMediaResolver.Resolved r = resolver.resolve(user, List.of(it.assetId().toString()));
            String kind = r.types().get(0);
            if (!"IMAGE".equals(kind) && !"VIDEO".equals(kind)) {
                throw new BadRequestException("A story can only carry a photo or a video.", "MEDIA_KIND_NOT_ALLOWED");
            }
            story = stories.createStory(user, kind, visibility, r.urls().get(0), r.thumbnailUrl(), text, life, r.ids().get(0),
                    it.fitMode(), it.focalX(), it.focalY(), it.altText(), targetIdOf(job));
        }
        return new Created("STORY", story.getStoryId(), storyState(story));
    }

    private Created createHighlight(JobRow job, UUID user) {
        HighlightSpec spec = payload(job, "highlight", HighlightSpec.class);
        if (spec == null || spec.title() == null || spec.title().isBlank()) {
            throw new BadRequestException("A highlight needs a title.", "INVALID_ITEMS");
        }
        String cover = null;
        if (spec.coverStoryId() != null) {
            for (StoryByAuthorEntity s : stories.activeStoriesFor(user, user)) {
                if (s.getStoryId().equals(spec.coverStoryId())) { cover = s.getThumbnailUrl() != null ? s.getThumbnailUrl() : s.getMediaUrl(); break; }
            }
        }
        int order = highlights.listFor(user).size();
        var h = highlights.createHighlight(user, spec.title().trim(), cover, order, targetIdOf(job));
        if (spec.storyIds() != null) {
            for (UUID story : spec.storyIds()) highlights.addStoryToHighlight(h.getHighlightId(), story, user);
        }
        return new Created("HIGHLIGHT", h.getHighlightId(), TargetState.PUBLISHED);
    }

    private Created applyProfileImage(JobRow job, List<ItemRow> items, UUID user) {
        if (items.size() != 1 || items.get(0).video()) {
            throw new BadRequestException("An avatar or cover is exactly one photo.", "INVALID_ITEMS");
        }
        ItemRow it = items.get(0);
        PostMediaResolver.Resolved r = resolver.resolve(user, List.of(it.assetId().toString()));
        if (!"IMAGE".equals(r.types().get(0))) throw new BadRequestException("An avatar or cover is a photo.", "INVALID_ITEMS");
        boolean cover = "COVER".equals(job.kind());
        profiles.applyProfileImage(user, cover, it.assetId(), r.urls().get(0), r.thumbnailUrl());
        return new Created(job.kind(), it.assetId(), imageState(it.assetId()));
    }

    /** Undoes an avatar/cover job's effect (cancelled while held, or refused by moderation); a no-op for every other kind. */
    public void undoProfileImage(JobRow job) {
        if (job.targetId() == null || !("AVATAR".equals(job.kind()) || "COVER".equals(job.kind()))) return;
        profiles.clearProfileImage(job.userId(), "COVER".equals(job.kind()), job.targetId());
    }

    /** Chat uploads belong to the chat attachment pipeline; the job only mirrors it. */
    private Created trackChat(JobRow job) {
        ChatSpec spec = payload(job, "chat", ChatSpec.class);
        if (spec == null || spec.attachmentId() == null) throw new BadRequestException("A chat job needs the attachment id.", "INVALID_ITEMS");
        return new Created("CHAT_ATTACHMENT", spec.attachmentId(), chatState(spec.attachmentId()));
    }

    // ── state of an existing target ───────────────────────────────────────────

    public TargetState state(JobRow job) {
        UUID id = job.targetId();
        if (id == null) return TargetState.GONE;
        try {
            return switch (job.kind()) {
                case "POST", "REEL" -> {
                    PostByIdEntity p = posts.getById(id);
                    yield p == null ? TargetState.GONE : postState(p);
                }
                case "STORY" -> {
                    // a story row lives 24h; once gone it is "published and expired", not a failure
                    yield TargetState.PUBLISHED;
                }
                case "CHAT_ATTACHMENT" -> chatState(id);
                case "AVATAR", "COVER" -> imageState(id);
                default -> TargetState.PUBLISHED;
            };
        } catch (RuntimeException e) {
            log.debug("[CREATE] state of target {} unavailable: {}", id, e.getMessage());
            return TargetState.PENDING_REVIEW;
        }
    }

    private TargetState postState(PostByIdEntity p) {
        String status = p.getStatus() == null ? "PUBLISHED" : p.getStatus().toUpperCase(Locale.ROOT);
        return switch (status) {
            case "PUBLISHED" -> gate.hasWaits(p.getId()) ? TargetState.PENDING_REVIEW : TargetState.PUBLISHED;
            case "REMOVED", "REJECTED" -> TargetState.REJECTED;
            case "DELETED", "ARCHIVED" -> TargetState.GONE;
            default -> TargetState.PENDING_REVIEW;       // PENDING_REVIEW, HELD, DRAFT...: hidden
        };
    }

    private TargetState storyState(StoryByAuthorEntity s) {
        String m = s.getModerationStatus();
        if (m == null || m.isBlank() || "APPROVED".equalsIgnoreCase(m) || "PUBLISHED".equalsIgnoreCase(m)) return TargetState.PUBLISHED;
        if ("REJECTED".equalsIgnoreCase(m) || "REMOVED".equalsIgnoreCase(m)) return TargetState.REJECTED;
        return TargetState.PENDING_REVIEW;
    }

    /**
     * An avatar or cover is the asset itself. In ENFORCE an asset that is not approved yet is held (the proxy withholds its
     * URL), so the job waits in MODERATION_PENDING; a refused one rejects the job. Fail closed on a lookup error.
     */
    private TargetState imageState(UUID assetId) {
        try {
            if (gate.unapproved(List.of(assetId.toString())).isEmpty()) return TargetState.PUBLISHED;
            var info = moderationStore == null ? java.util.Optional.<ak.dev.nibras.app.moderation.safety.MediaModerationStore.BlockInfo>empty()
                    : moderationStore.blockInfo(assetId);
            return info.isPresent() && ak.dev.nibras.app.moderation.safety.MediaModerationStore.REJECTED.equals(info.get().state())
                    ? TargetState.REJECTED : TargetState.PENDING_REVIEW;
        } catch (RuntimeException e) {
            log.debug("[CREATE] moderation state of {} unavailable: {}", assetId, e.getMessage());
            return TargetState.PENDING_REVIEW;
        }
    }

    private TargetState chatState(UUID attachmentId) {
        var store = chatAttachments.getIfAvailable();
        if (store == null) return TargetState.PENDING_REVIEW;
        return store.find(attachmentId).map(a -> switch (String.valueOf(a.state())) {
            case "READY" -> TargetState.PUBLISHED;
            case "BLOCKED" -> TargetState.REJECTED;
            case "DELETED" -> TargetState.GONE;
            default -> TargetState.PENDING_REVIEW;
        }).orElse(TargetState.GONE);
    }

    private <T> T payload(JobRow job, String field, Class<T> type) {
        try {
            if (job.payloadJson() == null) return null;
            var n = json.readTree(job.payloadJson()).get(field);
            return n == null || n.isNull() ? null : json.treeToValue(n, type);
        } catch (Exception e) {
            throw new BadRequestException("The job's " + field + " is not readable.", "INVALID_ITEMS");
        }
    }
}
