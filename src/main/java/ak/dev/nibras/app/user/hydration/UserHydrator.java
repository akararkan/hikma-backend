package ak.dev.nibras.app.user.hydration;

import java.util.List;
import ak.dev.nibras.app.common.jdbc.hydration.LazyRelations;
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
 * The profile of loaded users. It is not read with the user — most requests
 * only need the user row (the signed-in principal is loaded on every request)
 * — but the first time one of them is asked for it, and then for every user
 * of that result set in one query. The profiles in turn read their own lists
 * (links, contacts, …) the same way, see {@link UserProfileHydrator}.
 */
@Component
public class UserHydrator implements AggregateHydrator<User> {

    private final UserProfileRepository profiles;
    private final UserProfileHydrator profileRelations;

    public UserHydrator(@Lazy UserProfileRepository profiles, @Lazy UserProfileHydrator profileRelations) {
        this.profiles = profiles;
        this.profileRelations = profileRelations;
    }

    @Override
    public Class<User> type() {
        return User.class;
    }

    @Override
    public void hydrate(Collection<User> users) {
        LazyRelations<User> lazy = new LazyRelations<>(users, (relation, batch) -> loadProfiles(batch));
        users.forEach(u -> u.lazy(lazy));
    }

    private void loadProfiles(List<User> batch) {
        List<UserProfile> rows = profiles.findRowsByUserIds(Sql.uuids(batch.stream().map(User::getId).toList()));
        profileRelations.hydrate(rows);                 // one result set: their lists are read together, if at all
        Map<UUID, UserProfile> byUserId = rows.stream()
                .collect(Collectors.toMap(UserProfile::getUserId, p -> p, (a, b) -> a));
        for (User user : batch) {
            UserProfile profile = byUserId.get(user.getId());
            if (profile != null) profile.setUser(user);
            user.fillProfile(profile);
        }
    }
}
