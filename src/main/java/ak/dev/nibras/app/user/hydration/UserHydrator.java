package ak.dev.nibras.app.user.hydration;

import ak.dev.nibras.app.common.jdbc.Sql;
import ak.dev.nibras.app.common.jdbc.hydration.AggregateHydrator;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.entity.UserProfile;
import ak.dev.nibras.app.user.repository.UserProfileRepository;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Attaches the profile <em>row</em> to every loaded user — one query for the
 * whole result set. That is what {@code User.getProfileImage()}, {@code getLocation()},
 * … read. The profile's own lists (links, contacts, attachments, specializations)
 * are deliberately not loaded here: users are read on every request, the lists
 * only on profile screens (see {@link UserProfileHydrator}).
 */
@Component
public class UserHydrator implements AggregateHydrator<User> {

    private final UserProfileRepository profiles;

    public UserHydrator(@Lazy UserProfileRepository profiles) {
        this.profiles = profiles;
    }

    @Override
    public Class<User> type() {
        return User.class;
    }

    @Override
    public void hydrate(Collection<User> users) {
        Map<UUID, UserProfile> byUserId = profiles
                .findRowsByUserIds(Sql.uuids(users.stream().map(User::getId).toList()))
                .stream().collect(Collectors.toMap(UserProfile::getUserId, p -> p, (a, b) -> a));
        for (User user : users) {
            UserProfile profile = byUserId.get(user.getId());
            if (profile != null) {
                profile.markRelationsUnloaded();
                profile.setUser(user);
            }
            user.setProfile(profile);
        }
    }
}
