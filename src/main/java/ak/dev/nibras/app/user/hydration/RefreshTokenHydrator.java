package ak.dev.nibras.app.user.hydration;

import ak.dev.nibras.app.common.jdbc.hydration.LazyRelations;
import ak.dev.nibras.app.common.jdbc.hydration.AggregateHydrator;
import ak.dev.nibras.app.user.entity.RefreshToken;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The user a refresh token belongs to — read on first use, one query for the
 * whole result set.
 */
@Component
public class RefreshTokenHydrator implements AggregateHydrator<RefreshToken> {

    private final UserRepository users;

    public RefreshTokenHydrator(@Lazy UserRepository users) {
        this.users = users;
    }

    @Override
    public Class<RefreshToken> type() {
        return RefreshToken.class;
    }

    @Override
    public void hydrate(Collection<RefreshToken> tokens) {
        LazyRelations<RefreshToken> lazy = new LazyRelations<>(tokens, (relation, batch) -> {
            Map<UUID, User> byId = users.findAllById(batch.stream()
                            .map(RefreshToken::getUserId).filter(Objects::nonNull).distinct().toList())
                    .stream().collect(Collectors.toMap(User::getId, u -> u, (a, b) -> a));
            batch.forEach(token -> token.fillUser(byId.get(token.getUserId())));
        });
        tokens.forEach(token -> token.lazy(lazy));
    }
}
