package ak.dev.nibras.app.moderation.text.effect;

import ak.dev.nibras.app.guest.events.GuestPurge;
import ak.dev.nibras.app.guest.events.GuestVisibilityChangedPublisher;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.service.ModerationSubmission;
import ak.dev.nibras.app.moderation.text.job.RescanEffect;
import ak.dev.nibras.app.moderation.text.job.RescanSource;
import ak.dev.nibras.app.moderation.text.service.TextModerationService;
import ak.dev.nibras.app.user.entity.UserProfile;
import ak.dev.nibras.app.user.repository.UserProfileRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/**
 * The rescan lane and the review/appeal overturn for a person's BIO (text moderation v2). The decision's entity is {@code USER} and its ref is
 * {@code <userId>:bio}; a name decision ({@code <userId>:display_name}) has no source here (names are only looked at again by the nightly name sweep,
 * which never changes a name), so the lane closes it without action.
 *
 * <p>raise: {@code limit}, {@code hold}, {@code block} and {@code escalate} all set {@code user_profiles.bio_limited}: the bio is then shown to its
 * owner only, and guests, search and share cards get none. {@code profile_flagged} is deliberately NOT written (it hides the whole profile; see
 * docs/moderation/PHASE3_BACKEND.md for the owner decision). release: an overturned limit or late hold clears the flag.</p>
 */
@Component
public class ProfileTextEffect implements RescanSource, RescanEffect {

    private final UserProfileRepository profiles;
    private final JdbcTemplate jdbc;
    private final ObjectProvider<GuestVisibilityChangedPublisher> guest;
    private final ObjectProvider<ak.dev.nibras.app.user.search.service.UserSearchService> userSearch;

    public ProfileTextEffect(UserProfileRepository profiles, JdbcTemplate jdbc, ObjectProvider<GuestVisibilityChangedPublisher> guest,
                             ObjectProvider<ak.dev.nibras.app.user.search.service.UserSearchService> userSearch) {
        this.profiles = profiles;
        this.jdbc = jdbc;
        this.guest = guest;
        this.userSearch = userSearch;
    }

    @Override
    public boolean supports(String entityType) {
        return "USER".equals(entityType);
    }

    @Override
    public Optional<Item> load(String entityType, String entityRef) {
        UUID id = bioUser(entityRef);
        if (id == null) return Optional.empty();
        UserProfile p = profiles.findByUserId(id).orElse(null);
        if (p == null || p.getProfileBio() == null || p.getProfileBio().isBlank()) return Optional.empty();
        // the bio is a PROFILE text: the field name "profile_bio" maps to the bio surface; CONTENT_ANNOTATION is only a carrier type for the submission
        return Optional.of(new Item(ModerationSubmission.of(ModeratedEntityType.CONTENT_ANNOTATION, entityRef, id).field("profile_bio", p.getProfileBio()), false));
    }

    @Override
    public void raise(String entityType, String entityRef, TextModerationService.Verdict verdict) {
        UUID id = bioUser(entityRef);
        if (id == null || verdict.action().equals("allow") || verdict.action().equals("nudge")) return;
        write(id, true);
    }

    @Override
    public void release(String entityType, String entityRef, String action) {
        UUID id = bioUser(entityRef);
        if (id != null) write(id, false);
    }

    private void write(UUID userId, boolean limited) {
        jdbc.update("UPDATE user_profiles SET bio_limited = ? WHERE user_id = ? AND COALESCE(bio_limited, false) <> ?", limited, userId, limited);
        GuestPurge.user(guest.getIfAvailable(), userId);
        var s = userSearch.getIfAvailable();
        if (s != null) s.indexAsync(userId);
    }

    private static UUID bioUser(String ref) {
        if (ref == null || !ref.endsWith(":bio")) return null;
        try {
            return UUID.fromString(ref.substring(0, ref.length() - 4));
        } catch (RuntimeException e) {
            return null;
        }
    }
}
