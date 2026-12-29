package ak.dev.nibras.app.media.controller;

import ak.dev.nibras.app.chat.attachments.ChatMediaProperties;
import ak.dev.nibras.app.media.image.ImageOptimizationProperties;
import ak.dev.nibras.app.media.video.VideoLimits;
import ak.dev.nibras.app.media.video.VideoProperties;
import ak.dev.nibras.app.moderation.workflow.WorkflowProperties;
import ak.dev.nibras.app.user.entity.User;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.*;

/**
 * What the media stack can do for THIS caller right now (docs/media/MEDIA_CAPABILITIES.md) — so clients switch to the
 * presigned optimized-image upload, show the right video limit, and hide chat media features that are switched off,
 * without hard-coding server configuration. Optional auth: an anonymous caller gets the global answer (optimized only at a
 * 100 % rollout).
 *
 * <p>Additive and cheap (configuration only, no I/O). Clients should cache it for a few minutes and re-read on app start.</p>
 */
@RestController
@RequestMapping("/api/v1/media")
public class MediaCapabilitiesController {

    /** Mirrors ImageOptimizationService.ACCEPTED_MIME (the server re-validates by content anyway). */
    static final List<String> IMAGE_MIME = List.of("image/jpeg", "image/png", "image/webp", "image/avif", "image/gif");

    private final ImageOptimizationProperties images;
    private final VideoProperties videos;
    private final ObjectProvider<ChatMediaProperties> chat;
    private final ObjectProvider<WorkflowProperties> workflow;

    public MediaCapabilitiesController(ImageOptimizationProperties images, VideoProperties videos,
                                       ObjectProvider<ChatMediaProperties> chat, ObjectProvider<WorkflowProperties> workflow) {
        this.images = images; this.videos = videos; this.chat = chat; this.workflow = workflow;
    }

    @GetMapping("/capabilities")
    public Map<String, Object> capabilities(@AuthenticationPrincipal User user) {
        UUID me = user == null ? null : user.getId();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("version", 1);
        out.put("images", images(me));
        out.put("videos", videos());
        ChatMediaProperties c = chat.getIfAvailable();
        if (c != null) out.put("chat", chat(c));
        WorkflowProperties w = workflow.getIfAvailable();
        if (w != null) {
            out.put("moderation", Map.of(
                    "workflowMode", w.getMode().name(),
                    // ENFORCE: new uploads stay private (owner sees "Under review") until approved — poll /media/{id}/status.
                    "newUploadsHeldUntilApproved", w.getMode().enforcing(),
                    "statusEndpoint", "/api/v1/media/{id}/status",
                    "appealEndpoint", "/api/v1/media/{id}/appeal"));
        }
        return out;
    }

    Map<String, Object> images(UUID me) {
        boolean optimized = images.active() && images.inRollout(me);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mode", images.getMode() == null ? "OFF" : images.getMode().toUpperCase(Locale.ROOT));
        // OPTIMIZED: upload through the presigned API below and render the opt* variants; LEGACY: keep today's upload.
        m.put("uploadApi", optimized ? "OPTIMIZED" : "LEGACY");
        m.put("optimizedForMe", optimized);
        m.put("maxUploadBytes", images.getLimits().getMaxUploadBytes());
        m.put("acceptedMime", IMAGE_MIME);
        m.put("heicAccepted", false);   // convert HEIC/HEIF to JPEG on the device (IMAGE_HEIC_UNSUPPORTED otherwise)
        m.put("endpoints", Map.of(
                "uploadUrl", "/api/v1/media/images/upload-url",
                "complete", "/api/v1/media/images/{id}/complete",
                "status", "/api/v1/media/images/{id}"));
        return m;
    }

    Map<String, Object> videos() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mode", videos.getMode());
        m.put("enforced", videos.getLimits().isEnforce());
        Map<String, Object> bytes = new LinkedHashMap<>();
        Map<String, Object> display = new LinkedHashMap<>();
        Map<String, Object> seconds = new LinkedHashMap<>();
        for (String uc : videos.getUseCases().keySet()) {
            long b = videos.maxUploadBytesFor(uc);
            bytes.put(uc, b);
            display.put(uc, VideoLimits.humanMb(b));
            seconds.put(uc, videos.maxDurationSFor(uc));
        }
        m.put("maxUploadBytes", bytes);
        m.put("maxDisplay", display);
        m.put("maxDurationSeconds", seconds);
        m.put("endpoints", Map.of(
                "limits", "/api/v1/media/videos/limits?useCase={useCase}",
                "uploadUrl", "/api/v1/media/videos/upload-url",
                "complete", "/api/v1/media/videos/{id}/complete",
                "status", "/api/v1/media/videos/{id}"));
        return m;
    }

    static Map<String, Object> chat(ChatMediaProperties c) {
        Map<String, Object> flags = new LinkedHashMap<>();
        flags.put("attachments", c.getFlags().isAttachments());
        flags.put("voice", c.getFlags().isVoice());
        flags.put("staticLocation", c.getFlags().isStaticLocation());
        flags.put("liveLocation", c.getFlags().isLiveLocation());
        flags.put("linkPreviews", c.getFlags().isLinkPreviews());
        Map<String, Object> limits = new LinkedHashMap<>();
        limits.put("voiceMaxSeconds", c.getLimits().getVoiceMaxSeconds());
        limits.put("photosPerSend", c.getLimits().getPhotosPerSend());
        limits.put("photoMaxBytes", c.getLimits().getPhotoMaxBytes());
        limits.put("videoMaxBytes", c.getLimits().getVideoMaxBytes());
        limits.put("fileMaxBytes", c.getLimits().getFileMaxBytes());
        limits.put("audioFileMaxBytes", c.getLimits().getAudioFileMaxBytes());
        limits.put("attachmentsPerMessage", c.getLimits().getAttachmentsPerMessage());
        limits.put("captionMaxChars", c.getLimits().getCaptionMaxChars());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("flags", flags);
        m.put("limits", limits);
        return m;
    }
}
