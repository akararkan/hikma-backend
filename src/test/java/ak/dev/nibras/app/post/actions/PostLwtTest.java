package ak.dev.nibras.app.post.actions;

import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import org.junit.jupiter.api.Test;
import org.springframework.data.cassandra.core.cql.CqlOperations;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** The one conditional writer of posts_by_id: the CQL it builds, its null-version rule, and the in-memory mirror. */
class PostLwtTest {

    final UUID id = UUID.randomUUID();

    @Test
    void theUpdateIsConditionalOnVersionAndStatus() {
        Map<String, Object> set = new LinkedHashMap<>();
        set.put("text_content", "hi");
        set.put("version", 5L);
        var s = PostLwt.build(id, 4L, "PUBLISHED", set);
        assertThat(s.cql()).isEqualTo("UPDATE posts_by_id SET text_content = ?, version = ? WHERE id = ? IF version = ? AND status = ?");
        assertThat(s.args()).containsExactly("hi", 5L, id, 4L, "PUBLISHED");
    }

    @Test
    void aNullOrZeroVersionMatchesTheRowsThatNeverHadOne() {
        Map<String, Object> set = Map.of("version", 1L);
        assertThat(PostLwt.build(id, null, "PUBLISHED", set).cql()).endsWith("IF version = null AND status = ?");
        assertThat(PostLwt.build(id, 0L, null, set).cql()).endsWith("IF version = null AND status = null");
        assertThat(PostLwt.build(id, 0L, null, set).args()).containsExactly(1L, id);
    }

    @Test
    void aColumnNameIsNeverSpliceableCql() {
        Map<String, Object> bad = new LinkedHashMap<>();
        bad.put("text_content = 'x' --", "y");
        assertThatThrownBy(() -> PostLwt.build(id, 1L, "PUBLISHED", bad)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PostLwt.build(id, 1L, "PUBLISHED", Map.of())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void updateReturnsWhetherTheTransactionWasApplied() {
        CqlOperations cql = mock(CqlOperations.class);
        when(cql.execute(anyString(), any(Object[].class))).thenReturn(true).thenReturn(false);
        PostLwt lwt = new PostLwt(cql);
        assertThat(lwt.update(id, 1L, "PUBLISHED", Map.of("version", 2L))).isTrue();
        assertThat(lwt.update(id, 1L, "PUBLISHED", Map.of("version", 2L))).isFalse();
    }

    @Test
    void scrubEmptiesTheWordsAndFilesButKeepsIdentity() {
        CqlOperations cql = mock(CqlOperations.class);
        new PostLwt(cql).scrub(id, Instant.now());
        verify(cql).execute(argThat((String q) -> q.contains("text_content = ?") && q.contains("media_urls = ?") && q.contains("thumbnail_url = ?")
                && !q.contains(", status = ?") && !q.startsWith("UPDATE posts_by_id SET status") && !q.contains("author_id") && q.endsWith("WHERE id = ? IF status = 'DELETED'")), any(Object[].class));
    }

    @Test
    void applyToMirrorsEveryColumnTheServiceWrites() {
        PostByIdEntity p = new PostByIdEntity();
        Instant now = Instant.now();
        Map<String, Object> set = new LinkedHashMap<>();
        set.put("text_content", "t"); set.put("visibility", "ONLY_ME"); set.put("status", "DELETED"); set.put("location_name", "L");
        set.put("location_lat", 1.5); set.put("location_lng", 2.5); set.put("topic_id", 9); set.put("limited", Boolean.TRUE);
        set.put("media_urls", List.of("u")); set.put("media_types", List.of("IMAGE")); set.put("media_ids", List.of("i"));
        set.put("thumbnail_url", "th"); set.put("version", 3L); set.put("edited_at", now); set.put("deleted_at", now);
        set.put("purge_after", now); set.put("status_before_delete", "PUBLISHED"); set.put("moderator_hold", Boolean.TRUE); set.put("updated_at", now);
        PostLwt.applyTo(p, set);
        assertThat(p.getTextContent()).isEqualTo("t");
        assertThat(p.getStatus()).isEqualTo("DELETED");
        assertThat(p.getVersion()).isEqualTo(3L);
        assertThat(p.getStatusBeforeDelete()).isEqualTo("PUBLISHED");
        assertThat(p.getModeratorHold()).isTrue();
        assertThat(p.getMediaIds()).containsExactly("i");
        assertThatThrownBy(() -> PostLwt.applyTo(p, Map.of("mystery", 1))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aNullValueClearsTheColumn() {
        PostByIdEntity p = new PostByIdEntity();
        p.setTextContent("x");
        Map<String, Object> clear = new LinkedHashMap<>();
        clear.put("text_content", null);
        PostLwt.applyTo(p, clear);
        assertThat(p.getTextContent()).isNull();
    }
}
