package ak.dev.nibras.app.knowledge.service;

import ak.dev.nibras.app.knowledge.entity.Madhhab;
import ak.dev.nibras.app.knowledge.entity.Topic;
import ak.dev.nibras.app.knowledge.repository.MadhhabRepository;
import ak.dev.nibras.app.knowledge.repository.TopicRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Cached reads of the knowledge taxonomy (topics + madhhabs). These are
 * tiny, effectively-static vocabularies hit by every profile editor and
 * specialization picker — a Redis cache turns the repeated full-table read
 * into one DB hit per TTL window. Both vocabularies change only via
 * migrations, so a long TTL is safe.
 */
@Service
@RequiredArgsConstructor
public class KnowledgeVocabularyService {

    private final TopicRepository   topicRepository;
    private final MadhhabRepository madhhabRepository;

    @Cacheable("knowledge-topics")
    @Transactional(readOnly = true)
    public List<Topic> allTopics() {
        // Retired rows leave the pickers but stay findById-resolvable, so
        // existing profile references never orphan (admin soft-retire).
        // A mutable ArrayList on purpose: the cache serializer writes no type
        // header for the immutable list Stream.toList() returns, and the entry
        // then fails to read back (every request for the next hour was a 500).
        // Approved, public and not retired: pending proposals and hidden topics
        // never reach a picker.
        return topicRepository.findAll().stream()
                .filter(ak.dev.nibras.app.knowledge.entity.Topic::isUsable)
                .sorted(java.util.Comparator.comparingInt(ak.dev.nibras.app.knowledge.entity.Topic::getSortOrder)
                        .thenComparing(ak.dev.nibras.app.knowledge.entity.Topic::getNameEn,
                                String.CASE_INSENSITIVE_ORDER))
                .collect(Collectors.toCollection(ArrayList::new));
    }

    @Cacheable("knowledge-madhhabs")
    @Transactional(readOnly = true)
    public List<Madhhab> allMadhhabs() {
        return madhhabRepository.findAll().stream()
                .filter(m -> m.getArchivedAt() == null)
                .collect(Collectors.toCollection(ArrayList::new));
    }
}
