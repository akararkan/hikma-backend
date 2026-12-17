package ak.dev.nibras.app.user.hydration;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.hydration.AggregateCascade;
import ak.dev.nibras.app.user.entity.UserAttachment;
import ak.dev.nibras.app.user.entity.UserContact;
import ak.dev.nibras.app.user.entity.UserLink;
import ak.dev.nibras.app.user.entity.UserProfile;
import ak.dev.nibras.app.user.entity.UserTopicSpecialization;
import ak.dev.nibras.app.user.entity.UserTopicSpecializationId;
import ak.dev.nibras.app.user.repository.UserAttachmentRepository;
import ak.dev.nibras.app.user.repository.UserContactRepository;
import ak.dev.nibras.app.user.repository.UserLinkRepository;
import ak.dev.nibras.app.user.repository.UserTopicSpecializationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * Saving a profile also writes the rows it owns. The services edit
 * {@code profile.getLinks()} / {@code getContacts()} / {@code getAttachments()} /
 * {@code getSpecializations()} in memory and then save the profile; this brings
 * the four tables in line: new rows are inserted, kept rows updated, rows no
 * longer in the list deleted.
 *
 * <p>Skipped for a row-only profile (one reached through a {@code User}): its
 * lists were never loaded, so there is nothing to compare against.</p>
 */
@Component
@RequiredArgsConstructor
public class UserProfileCascade implements AggregateCascade<UserProfile> {

    private final UserLinkRepository links;
    private final UserContactRepository contacts;
    private final UserAttachmentRepository attachments;
    private final UserTopicSpecializationRepository specializations;

    @Override
    public Class<UserProfile> type() {
        return UserProfile.class;
    }

    @Override
    public void afterSave(UserProfile profile) {
        if (profile.listsPending()) return;        // never read, so never changed: nothing to write
        UUID profileId = profile.getId();

        profile.getLinks().forEach(l -> l.setProfileId(profileId));
        sync(profile.getLinks(), UserLink::getId, links, links.findIdsByProfileId(profileId), links::deleteByIds);

        profile.getContacts().forEach(c -> c.setProfileId(profileId));
        sync(profile.getContacts(), UserContact::getId, contacts, contacts.findIdsByProfileId(profileId),
                contacts::deleteByIds);

        profile.getAttachments().forEach(a -> a.setProfileId(profileId));
        sync(profile.getAttachments(), UserAttachment::getId, attachments,
                attachments.findIdsByProfileId(profileId), attachments::deleteByIds);

        // Specializations are keyed by (profile, topic) and always replaced as a set.
        specializations.deleteByProfileId(profileId);
        for (UserTopicSpecialization spec : profile.getSpecializations()) {
            Integer topicId = spec.getTopic() != null ? spec.getTopic().getId()
                    : spec.getId() != null ? spec.getId().getTopicId() : null;
            spec.setId(new UserTopicSpecializationId(profileId, topicId));
            specializations.insert(spec);
        }
    }

    /** Deletes stored rows that left the list, then inserts the new and updates the kept ones. */
    private static <T> void sync(List<T> current, Function<T, UUID> idOf, JdbcRepo<T, UUID> repository,
                                 List<UUID> storedIds, Function<UUID[], Integer> deleteByIds) {
        Set<UUID> kept = new HashSet<>();
        current.stream().map(idOf).filter(Objects::nonNull).forEach(kept::add);
        UUID[] removed = storedIds.stream().filter(id -> !kept.contains(id)).toArray(UUID[]::new);
        if (removed.length > 0) deleteByIds.apply(removed);
        if (!current.isEmpty()) repository.saveAll(current);
    }
}
