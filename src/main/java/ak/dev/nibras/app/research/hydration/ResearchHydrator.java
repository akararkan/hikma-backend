package ak.dev.nibras.app.research.hydration;

import ak.dev.nibras.app.common.jdbc.Sql;
import ak.dev.nibras.app.common.jdbc.hydration.AggregateHydrator;
import ak.dev.nibras.app.research.entity.Research;
import ak.dev.nibras.app.research.entity.ResearchContributor;
import ak.dev.nibras.app.research.entity.ResearchMedia;
import ak.dev.nibras.app.research.entity.ResearchSource;
import ak.dev.nibras.app.research.entity.ResearchTag;
import ak.dev.nibras.app.research.repository.ResearchContributorRepository;
import ak.dev.nibras.app.research.repository.ResearchMediaRepository;
import ak.dev.nibras.app.research.repository.ResearchSourceRepository;
import ak.dev.nibras.app.research.repository.ResearchTagRepository;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Completes loaded researches: author, media files, sources, contributors and
 * tags — five queries for the whole result set, whatever its size.
 */
@Component
@RequiredArgsConstructor
public class ResearchHydrator implements AggregateHydrator<Research> {

    private final UserRepository users;
    private final ResearchMediaRepository media;
    private final ResearchSourceRepository sources;
    private final ResearchContributorRepository contributors;
    private final ResearchTagRepository tags;

    @Override
    public Class<Research> type() {
        return Research.class;
    }

    @Override
    public void hydrate(Collection<Research> researches) {
        UUID[] ids = Sql.uuids(researches.stream().map(Research::getId).toList());

        Map<UUID, User> authors = users.findAllById(researches.stream()
                        .map(Research::getResearcherId).filter(Objects::nonNull).distinct().toList())
                .stream().collect(Collectors.toMap(User::getId, u -> u, (a, b) -> a));
        Map<UUID, List<ResearchMedia>> mediaByResearch = media.findByResearchIds(ids).stream()
                .collect(Collectors.groupingBy(ResearchMedia::getResearchId));
        Map<UUID, List<ResearchSource>> sourcesByResearch = sources.findByResearchIds(ids).stream()
                .collect(Collectors.groupingBy(ResearchSource::getResearchId));
        Map<UUID, List<ResearchContributor>> contributorsByResearch = contributors.findByResearchIds(ids).stream()
                .collect(Collectors.groupingBy(ResearchContributor::getResearchId));
        Map<UUID, List<ResearchTag>> tagsByResearch = tags.findByResearchIds(ids).stream()
                .collect(Collectors.groupingBy(ResearchTag::getResearchId));

        for (Research research : researches) {
            UUID id = research.getId();
            research.setResearcher(authors.get(research.getResearcherId()));
            research.setMediaFiles(new ArrayList<>(mediaByResearch.getOrDefault(id, List.of())));
            research.setSources(new ArrayList<>(sourcesByResearch.getOrDefault(id, List.of())));
            research.setContributors(new ArrayList<>(contributorsByResearch.getOrDefault(id, List.of())));
            research.setTags(new LinkedHashSet<>(tagsByResearch.getOrDefault(id, List.of())));
        }
    }
}
