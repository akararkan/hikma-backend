package ak.dev.nibras.app.post.actions;

import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** Nothing the author wrote (caption, location, comment) reaches a log line, an audit row, or an error message of these actions. */
class PostActionsLogScrubTest {

    static final String SECRET_OLD = "my-private-caption-OLD-9137";
    static final String SECRET_NEW = "my-private-caption-NEW-4471";
    final Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    Level before;

    @BeforeEach
    void capture() {
        before = root.getLevel();
        root.setLevel(Level.TRACE);                         // every level: debug lines too
        logs.start();
        root.addAppender(logs);
    }

    @AfterEach
    void release() {
        root.detachAppender(logs);
        root.setLevel(before);
    }

    private String everythingLogged() {
        StringBuilder sb = new StringBuilder();
        for (ILoggingEvent e : logs.list) {
            sb.append(e.getFormattedMessage()).append('\n');
            if (e.getThrowableProxy() != null) sb.append(e.getThrowableProxy().getMessage()).append('\n');
        }
        return sb.toString();
    }

    @Test
    void editDeleteRestoreAndFailuresLogNoWords() {
        PostWorld w = new PostWorld();
        PostByIdEntity p = w.text(SECRET_OLD);
        p.setLocationName("secret-place-5520");
        // make every best-effort step fail, so every warn / debug path runs
        doThrow(new IllegalStateException(SECRET_OLD)).when(w.search).deleteAsync(any());
        doThrow(new IllegalStateException(SECRET_NEW)).when(w.search).indexAsync(any());
        doThrow(new IllegalStateException(SECRET_OLD)).when(w.hashtags).clearEntitiesForPost(any(), any(), any());
        doThrow(new IllegalStateException(SECRET_NEW)).when(w.hashtags).reindexEntitiesForPost(any(), any(), any(), any(), any(), any(), any());
        doThrow(new IllegalStateException(SECRET_OLD)).when(w.byAuthor).save(any());
        doThrow(new IllegalStateException(SECRET_OLD)).when(w.byAuthor).deleteRow(any(), any(), any());

        w.service.applyEdit(p.getId(), w.author, w.text(SECRET_NEW, null));
        w.service.announceEdit(w.row(p.getId()), w.author, List.of("text"));
        w.service.deletePost(p.getId(), w.author);
        w.service.restorePost(p.getId(), w.author);

        assertThat(logs.list).as("the actions do log something").isNotEmpty();
        assertThat(everythingLogged()).doesNotContain(SECRET_OLD).doesNotContain(SECRET_NEW).doesNotContain("secret-place-5520");
    }

    @Test
    void theAuditRowBindsOnlyIdsActionAndFieldNames() {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        PostActionAudit audit = new PostActionAudit(jdbc);
        UUID post = UUID.randomUUID(), user = UUID.randomUUID();
        audit.record(post, user, PostActionAudit.EDIT, List.of("text", "location"));
        var sql = org.mockito.ArgumentCaptor.forClass(String.class);
        var params = org.mockito.ArgumentCaptor.forClass(SqlParameterSource.class);
        verify(jdbc).update(sql.capture(), params.capture());
        assertThat(sql.getValue()).doesNotContain("text_content").doesNotContain("body");
        assertThat(params.getValue().getParameterNames()).containsExactlyInAnyOrder("p", "u", "a", "f");
        assertThat(params.getValue().getValue("f")).isEqualTo("text,location");
    }

    @Test
    void aFailingAuditWriteLogsTheErrorClassOnly() {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        when(jdbc.update(anyString(), any(SqlParameterSource.class))).thenThrow(new IllegalStateException(SECRET_NEW));
        new PostActionAudit(jdbc).record(UUID.randomUUID(), UUID.randomUUID(), PostActionAudit.DELETE, List.of());
        assertThat(everythingLogged()).contains("IllegalStateException").doesNotContain(SECRET_NEW);
    }

    @Test
    void aFieldRefusalNeverEchoesTheValuesSent() {
        try {
            PostEditPolicy.parse(PostEditPolicyTest.post("TEXT"), PostEditPolicyTest.body("{\"mediaUrls\":[\"" + SECRET_NEW + "\"],\"caption\":\"" + SECRET_OLD + "\"}"));
        } catch (RuntimeException e) {
            assertThat(String.valueOf(e.getMessage())).doesNotContain(SECRET_NEW).doesNotContain(SECRET_OLD);
            assertThat(e.toString()).doesNotContain(SECRET_NEW).doesNotContain(SECRET_OLD);
        }
    }
}
