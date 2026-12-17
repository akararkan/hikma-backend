package ak.dev.nibras.app.research.hydration;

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

/** Completes loaded contributor rows with the contributing user — one query for the whole result set. */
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
        Map<UUID, User> byId = users.findAllById(rows.stream()
                        .map(ResearchContributor::getUserId).filter(Objects::nonNull).distinct().toList())
                .stream().collect(Collectors.toMap(User::getId, u -> u, (a, b) -> a));
        for (ResearchContributor row : rows) {
            row.setUser(byId.get(row.getUserId()));
        }
    }
}
