package ak.dev.nibras.app.user.hydration;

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

/** Completes loaded notifications with recipient, actor and last actor — one user query for the whole result set. */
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
        Set<UUID> ids = new LinkedHashSet<>();
        for (Notification n : notifications) {
            if (n.getUserId() != null) ids.add(n.getUserId());
            if (n.getActorId() != null) ids.add(n.getActorId());
            if (n.getLastActorId() != null) ids.add(n.getLastActorId());
        }
        if (ids.isEmpty()) return;
        Map<UUID, User> byId = users.findAllById(ids).stream()
                .collect(Collectors.toMap(User::getId, u -> u, (a, b) -> a));
        for (Notification n : notifications) {
            UUID userId = n.getUserId(), actorId = n.getActorId(), lastActorId = n.getLastActorId();
            n.setUser(userId == null ? null : byId.get(userId));
            n.setActor(actorId == null ? null : byId.get(actorId));
            n.setLastActor(lastActorId == null ? null : byId.get(lastActorId));
        }
    }
}
