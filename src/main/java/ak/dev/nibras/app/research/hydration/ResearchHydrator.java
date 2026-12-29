package ak.dev.nibras.app.research.hydration;

import ak.dev.nibras.app.common.jdbc.hydration.LazyRelations;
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
 * Relations of loaded researches — author, media files, sources, contributors
 * and tags. None is read when the research is; each is read the first time
 * something asks for it, for the whole result set in one query.
 */
@Component
@RequiredArgsConstructor
public class ResearchHydrator implements AggregateHydrator<Research> {

    private final UserRepository users;
    private final ResearchMediaRepository media;
    private final ResearchSourceRepository sources;
    private final ResearchContributorRepository contributors;
    private final ResearchTagRepository tags;
    private final ak.dev.nibras.app.knowledge.topics.TopicLinks topicLinks;

    @Override
    public Class<Research> type() {
        return Research.class;
    }

    @Override
    public void hydrate(Collection<Research> researches) {
        LazyRelations<Research> lazy = new LazyRelations<>(researches, this::load);
        researches.forEach(r -> r.lazy(lazy));
    }

    private void load(int relation, List<Research> batch) {
        UUID[] ids = Sql.uuids(batch.stream().map(Research::getId).toList());
        switch (relation) {
            case Research.REL_RESEARCHER -> {
                Map<UUID, User> authors = users.findAllById(batch.stream()
                                .map(Research::getResearcherId).filter(Objects::nonNull).distinct().toList())
                        .stream().collect(Collectors.toMap(User::getId, u -> u, (a, b) -> a));
                batch.forEach(r -> r.fillResearcher(authors.get(r.getResearcherId())));
            }
            case Research.REL_MEDIA -> {
                Map<UUID, List<ResearchMedia>> byResearch = media.findByResearchIds(ids).stream()
                        .collect(Collectors.groupingBy(ResearchMedia::getResearchId));
                batch.forEach(r -> r.fillMediaFiles(new ArrayList<>(byResearch.getOrDefault(r.getId(), List.of()))));
            }
            case Research.REL_SOURCES -> {
                Map<UUID, List<ResearchSource>> byResearch = sources.findByResearchIds(ids).stream()
                        .collect(Collectors.groupingBy(ResearchSource::getResearchId));
                batch.forEach(r -> r.fillSources(new ArrayList<>(byResearch.getOrDefault(r.getId(), List.of()))));
            }
            case Research.REL_CONTRIBUTORS -> {
                Map<UUID, List<ResearchContributor>> byResearch = contributors.findByResearchIds(ids).stream()
                        .collect(Collectors.groupingBy(ResearchContributor::getResearchId));
                batch.forEach(r -> r.fillContributors(new ArrayList<>(byResearch.getOrDefault(r.getId(), List.of()))));
            }
            case Research.REL_TAGS -> {
                Map<UUID, List<ResearchTag>> byResearch = tags.findByResearchIds(ids).stream()
                        .collect(Collectors.groupingBy(ResearchTag::getResearchId));
                batch.forEach(r -> r.fillTags(new LinkedHashSet<>(byResearch.getOrDefault(r.getId(), List.of()))));
            }
            case Research.REL_TOPICS -> {
                Map<UUID, List<ak.dev.nibras.app.knowledge.topics.TopicRef>> byResearch = topicLinks.refsFor(
                        ak.dev.nibras.app.knowledge.topics.TopicLinks.Kind.RESEARCH,
                        batch.stream().map(Research::getId).toList());
                batch.forEach(r -> r.fillTopics(byResearch.getOrDefault(r.getId(), List.of())));
            }
            default -> throw new IllegalArgumentException("Unknown Research relation " + relation);
        }
    }
}
