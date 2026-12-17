package ak.dev.nibras.app.user.hydration;

import ak.dev.nibras.app.common.jdbc.hydration.LazyRelations;
import ak.dev.nibras.app.common.jdbc.hydration.AggregateHydrator;
import ak.dev.nibras.app.user.entity.Notification;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The users a notification refers to (recipient, actor, last actor) — read on
 * first use, one query for the whole result set.
 */
@Component
public class NotificationHydrator implements AggregateHydrator<Notification> {

    private final UserRepository users;

    public NotificationHydrator(@Lazy UserRepository users) {
        this.users = users;
    }

    @Override
    public Class<Notification> type() {
        return Notification.class;
    }

    @Override
    public void hydrate(Collection<Notification> notifications) {
        LazyRelations<Notification> lazy = new LazyRelations<>(notifications, (relation, batch) -> {
            Set<UUID> ids = new LinkedHashSet<>();
            for (Notification n : batch) {
                if (n.getUserId() != null) ids.add(n.getUserId());
                if (n.getActorId() != null) ids.add(n.getActorId());
                if (n.getLastActorId() != null) ids.add(n.getLastActorId());
            }
            if (ids.isEmpty()) return;
            Map<UUID, User> byId = users.findAllById(ids).stream()
                    .collect(Collectors.toMap(User::getId, u -> u, (a, b) -> a));
            for (Notification n : batch) {
                UUID userId = n.getUserId(), actorId = n.getActorId(), lastActorId = n.getLastActorId();
                if (userId != null) n.fillUser(byId.get(userId));
                if (actorId != null) n.fillActor(byId.get(actorId));
                if (lastActorId != null) n.fillLastActor(byId.get(lastActorId));
            }
        });
        notifications.forEach(n -> n.lazy(lazy));
    }
}
