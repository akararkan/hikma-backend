package ak.dev.nibras.app.moderation.safety;

import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryLookupRepository;
import ak.dev.nibras.app.user.entity.UserProfile;
import ak.dev.nibras.app.user.repository.UserProfileRepository;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * "Reported media — always re-checked" (ShieldGemma brief §5.2). A user report targets a post / story / user, not a
 * media asset, so this maps the target to the assets it shows and queues each for a high-priority re-scan
 * ({@link SafetyIntake#recheck}, {@code reported=true}) — which marks the hold row {@code reported} and re-runs both models.
 *
 * <ul>
 *   <li>POST — its {@code media_ids}, plus any asset id found in its stored media URLs (older posts carry only URLs);</li>
 *   <li>STORY — the story's media asset;</li>
 *   <li>USER — the avatar and cover assets;</li>
 *   <li>other targets (comment, message, answer, research, question) carry text or non-asset files: nothing to re-scan here.</li>
 * </ul>
 *
 * Never throws: a failed look-up must not fail the report that triggered it (the report is the user's safety valve).
 * Inert when the second-opinion layer is OFF ({@code SafetyIntake.recheck} answers false).
 */
@Slf4j
@Component
public class ReportedMediaRescanner {

    private final SafetyIntake intake;
    private final PostByIdRepository posts;
    private final StoryLookupRepository storyLookup;
    private final StoryByAuthorRepository storiesByAuthor;
    private final UserProfileRepository profiles;
    private final MeterRegistry meters;

    public ReportedMediaRescanner(SafetyIntake intake, PostByIdRepository posts, StoryLookupRepository storyLookup,
                                  StoryByAuthorRepository storiesByAuthor, UserProfileRepository profiles, MeterRegistry meters) {
        this.intake = intake; this.posts = posts; this.storyLookup = storyLookup;
        this.storiesByAuthor = storiesByAuthor; this.profiles = profiles; this.meters = meters;
    }

    /** @return how many assets were queued for a re-scan */
    public int onReport(String targetType, UUID targetId) {
        if (targetType == null || targetId == null) return 0;
        int queued = 0;
        try {
            for (UUID asset : assetsOf(targetType, targetId)) {
                try {
                    if (intake.recheck(asset, true)) queued++;
                } catch (Exception e) {
                    log.warn("[SAFETY] re-check of reported asset {} failed: {}", asset, e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("[SAFETY] could not resolve the media of reported {} {}: {}", targetType, targetId, e.getMessage());
        }
        if (queued > 0) meters.counter("safety.report_rescan", "target", targetType.toLowerCase(Locale.ROOT)).increment(queued);
        return queued;
    }

    /** The media assets a reported target shows (de-duplicated, order-preserving). Package-visible for tests. */
    public List<UUID> assetsOf(String targetType, UUID targetId) {
        Set<UUID> out = new LinkedHashSet<>();
        switch (targetType.toUpperCase(Locale.ROOT)) {
            case "POST" -> posts.findById(targetId).ifPresent(p -> collectPost(p, out));
            case "STORY" -> storyLookup.findById(targetId).ifPresent(l ->
                    storiesByAuthor.activeStories(l.getAuthorId()).stream()
                            .filter(s -> targetId.equals(s.getStoryId()))
                            .forEach(s -> {
                                parse(s.getMediaAssetId()).ifPresent(out::add);
                                MediaHoldService.assetOfUrl(s.getMediaUrl()).ifPresent(out::add);
                            }));
            case "USER" -> profiles.findByUserId(targetId).ifPresent(pf -> collectProfile(pf, out));
            default -> { /* text-only or non-asset target */ }
        }
        return new ArrayList<>(out);
    }

    private static void collectPost(PostByIdEntity p, Set<UUID> out) {
        if (p.getMediaIds() != null) for (String id : p.getMediaIds()) parse(id).ifPresent(out::add);
        if (p.getMediaUrls() != null) for (String u : p.getMediaUrls()) MediaHoldService.assetOfUrl(u).ifPresent(out::add);
    }

    private static void collectProfile(UserProfile pf, Set<UUID> out) {
        if (pf.getAvatarMediaId() != null) out.add(pf.getAvatarMediaId());
        if (pf.getCoverMediaId() != null) out.add(pf.getCoverMediaId());
    }

    private static java.util.Optional<UUID> parse(String raw) {
        if (raw == null || raw.isBlank()) return java.util.Optional.empty();
        try { return java.util.Optional.of(UUID.fromString(raw.trim())); } catch (IllegalArgumentException e) { return java.util.Optional.empty(); }
    }
}
