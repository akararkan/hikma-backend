package ak.dev.nibras.app.research.hydration;

import ak.dev.nibras.app.common.jdbc.hydration.LazyRelations;
import ak.dev.nibras.app.common.jdbc.hydration.AggregateHydrator;
import ak.dev.nibras.app.research.entity.ResearchContributor;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The user behind each contributor row — read on first use, for the whole
 * result set in one query.
 */
@Component
@RequiredArgsConstructor
public class ResearchContributorHydrator implements AggregateHydrator<ResearchContributor> {

    private final UserRepository users;

    @Override
    public Class<ResearchContributor> type() {
        return ResearchContributor.class;
    }

    @Override
    public void hydrate(Collection<ResearchContributor> rows) {
        LazyRelations<ResearchContributor> lazy = new LazyRelations<>(rows, (relation, batch) -> {
            Map<UUID, User> byId = users.findAllById(batch.stream()
                            .map(ResearchContributor::getUserId).filter(Objects::nonNull).distinct().toList())
                    .stream().collect(Collectors.toMap(User::getId, u -> u, (a, b) -> a));
            batch.forEach(row -> row.fillUser(byId.get(row.getUserId())));
        });
        rows.forEach(row -> row.lazy(lazy));
    }
}
