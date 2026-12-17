package ak.dev.nibras.app.user.hydration;

import ak.dev.nibras.app.common.jdbc.hydration.LazyRelations;
import ak.dev.nibras.app.common.jdbc.Sql;
import ak.dev.nibras.app.common.jdbc.hydration.AggregateHydrator;
import ak.dev.nibras.app.knowledge.entity.Madhhab;
import ak.dev.nibras.app.knowledge.entity.Topic;
import ak.dev.nibras.app.knowledge.repository.MadhhabRepository;
import ak.dev.nibras.app.knowledge.repository.TopicRepository;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.entity.UserAttachment;
import ak.dev.nibras.app.user.entity.UserContact;
import ak.dev.nibras.app.user.entity.UserLink;
import ak.dev.nibras.app.user.entity.UserProfile;
import ak.dev.nibras.app.user.entity.UserTopicSpecialization;
import ak.dev.nibras.app.user.repository.UserAttachmentRepository;
import ak.dev.nibras.app.user.repository.UserContactRepository;
import ak.dev.nibras.app.user.repository.UserLinkRepository;
import ak.dev.nibras.app.user.repository.UserRepository;
import ak.dev.nibras.app.user.repository.UserTopicSpecializationRepository;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Relations of loaded profiles — the owning user, the madhhab, and the four
 * owned lists (links, contacts, attachments, topic specializations with their
 * topics). Each is read on first use, for the whole result set at once.
 */
@Component
public class UserProfileHydrator implements AggregateHydrator<UserProfile> {

    private final UserRepository users;
    private final UserLinkRepository links;
    private final UserContactRepository contacts;
    private final UserAttachmentRepository attachments;
    private final UserTopicSpecializationRepository specializations;
    private final TopicRepository topics;
    private final MadhhabRepository madhhabs;

    public UserProfileHydrator(@Lazy UserRepository users, UserLinkRepository links,
                               UserContactRepository contacts, UserAttachmentRepository attachments,
                               UserTopicSpecializationRepository specializations,
                               TopicRepository topics, MadhhabRepository madhhabs) {
        this.users = users;
        this.links = links;
        this.contacts = contacts;
        this.attachments = attachments;
        this.specializations = specializations;
        this.topics = topics;
        this.madhhabs = madhhabs;
    }

    @Override
    public Class<UserProfile> type() {
        return UserProfile.class;
    }

    @Override
    public void hydrate(Collection<UserProfile> profiles) {
        LazyRelations<UserProfile> lazy = new LazyRelations<>(profiles, this::load);
        profiles.forEach(p -> p.lazy(lazy));
    }

    private void load(int relation, List<UserProfile> batch) {
        switch (relation) {
            case UserProfile.REL_USER -> {
                Map<UUID, User> userById = users.findAllById(batch.stream()
                                .map(UserProfile::getUserId).filter(Objects::nonNull).distinct().toList())
                        .stream().collect(Collectors.toMap(User::getId, u -> u, (a, b) -> a));
                for (UserProfile profile : batch) {
                    User user = userById.get(profile.getUserId());
                    if (user != null) user.setProfile(profile);   // points back at this very profile
                    profile.fillUser(user);
                }
            }
            case UserProfile.REL_MADHHAB -> {
                List<Integer> madhhabIds = batch.stream()
                        .map(UserProfile::getMadhhabId).filter(Objects::nonNull).distinct().toList();
                Map<Integer, Madhhab> madhhabById = madhhabIds.isEmpty() ? Map.of()
                        : madhhabs.findAllById(madhhabIds).stream().collect(Collectors.toMap(Madhhab::getId, m -> m));
                batch.forEach(p -> p.fillMadhhab(p.getMadhhabId() == null ? null : madhhabById.get(p.getMadhhabId())));
            }
            case UserProfile.REL_LISTS -> loadLists(batch);
            default -> throw new IllegalArgumentException("Unknown UserProfile relation " + relation);
        }
    }

    /** Links, contacts, attachments and topic specializations (with their topics): four queries, plus one for the topics. */
    private void loadLists(List<UserProfile> batch) {
        UUID[] ids = Sql.uuids(batch.stream().map(UserProfile::getId).toList());

        Map<UUID, List<UserLink>> linksByProfile = links.findByProfileIds(ids).stream()
                .collect(Collectors.groupingBy(UserLink::getProfileId));
        Map<UUID, List<UserContact>> contactsByProfile = contacts.findByProfileIds(ids).stream()
                .collect(Collectors.groupingBy(UserContact::getProfileId));
        Map<UUID, List<UserAttachment>> attachmentsByProfile = attachments.findByProfileIds(ids).stream()
                .collect(Collectors.groupingBy(UserAttachment::getProfileId));

        List<UserTopicSpecialization> specs = specializations.findByProfileIds(ids);
        Map<Integer, Topic> topicById = specs.isEmpty() ? Map.of()
                : topics.findAllById(specs.stream().map(s -> s.getId().getTopicId()).distinct().toList())
                        .stream().collect(Collectors.toMap(Topic::getId, t -> t));
        specs.forEach(s -> s.setTopic(topicById.get(s.getId().getTopicId())));
        Map<UUID, List<UserTopicSpecialization>> specsByProfile = specs.stream()
                .collect(Collectors.groupingBy(s -> s.getId().getProfileId()));

        for (UserProfile profile : batch) {
            UUID id = profile.getId();
            profile.fillLists(
                    new ArrayList<>(specsByProfile.getOrDefault(id, List.of())),
                    new ArrayList<>(linksByProfile.getOrDefault(id, List.of())),
                    new ArrayList<>(contactsByProfile.getOrDefault(id, List.of())),
                    new ArrayList<>(attachmentsByProfile.getOrDefault(id, List.of())));
        }
    }
}
