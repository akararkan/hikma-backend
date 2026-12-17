package ak.dev.nibras.app.common.jdbc.hydration;

import ak.dev.nibras.app.common.jdbc.Aggregates;
import ak.dev.nibras.app.qna.entity.Question;
import ak.dev.nibras.app.user.entity.User;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Relations are read on first use, once, for the whole result set — and never
 * over something the caller assigned.
 */
class LazyRelationsTest {

    private final List<String> queries = new ArrayList<>();

    private List<Question> resultSet(int size) {
        List<Question> rows = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            Question q = new Question();
            q.setId(UUID.randomUUID());
            q.setAuthorId(UUID.randomUUID());
            rows.add(q);
        }
        LazyRelations<Question> lazy = new LazyRelations<>(rows, (relation, batch) -> {
            if (relation == Question.REL_TAGS) {
                queries.add("tags of " + batch.size());
                batch.forEach(q -> q.fillTags(new LinkedHashSet<>(Set.of("tag-of-" + q.getId()))));
            } else {
                queries.add("authors of " + batch.size());
                batch.forEach(q -> {
                    User author = new User();
                    author.setId(q.getAuthorId());
                    q.fillAuthor(author);
                });
            }
        });
        rows.forEach(q -> q.lazy(lazy));
        return rows;
    }

    @Test
    void nothingIsReadUntilARelationIsAskedFor() {
        List<Question> page = resultSet(20);

        page.forEach(q -> assertThat(q.getAuthorId()).isNotNull());   // the id is a column: no read
        assertThat(queries).isEmpty();
    }

    @Test
    void firstAccessReadsTheRelationForTheWholeResultSetOnce() {
        List<Question> page = resultSet(20);

        for (Question q : page) {
            assertThat(q.getTags()).containsExactly("tag-of-" + q.getId());
        }
        assertThat(queries).containsExactly("tags of 20");

        page.forEach(q -> assertThat(q.getAuthor().getId()).isEqualTo(q.getAuthorId()));
        assertThat(queries).containsExactly("tags of 20", "authors of 20");
    }

    @Test
    void anAssignedRelationIsNeverOverwritten() {
        List<Question> page = resultSet(3);
        Question edited = page.get(0);
        edited.setTags(new LinkedHashSet<>(Set.of("assigned")));

        assertThat(page.get(1).getTags()).hasSize(1);                 // triggers the read for the page
        assertThat(edited.getTags()).containsExactly("assigned");
    }

    @Test
    void anObjectThatWasNotReadFromTheDatabaseBehavesLikeAPlainObject() {
        Question fresh = Question.builder().title("t").build();

        assertThat(fresh.getTags()).isEmpty();
        assertThat(fresh.getAuthor()).isNull();
        assertThat(queries).isEmpty();
    }

    @Test
    void refreshCopiesColumnsAndForgetsRelationsWithoutReadingThem() {
        Question inHand = resultSet(1).get(0);
        inHand.getTags();                                             // loaded once
        queries.clear();

        Question reRead = resultSet(1).get(0);
        reRead.setId(inHand.getId());
        reRead.setAuthorId(inHand.getAuthorId());
        reRead.setAnswerCount(7L);

        Aggregates.refresh(inHand, reRead);

        assertThat(inHand.getAnswerCount()).isEqualTo(7L);
        assertThat(queries).isEmpty();                                // the refresh itself read no relation
        assertThat(inHand.getTags()).containsExactly("tag-of-" + inHand.getId());
        assertThat(queries).containsExactly("tags of 1");             // read again on demand, for this object
    }
}
