package ak.dev.nibras.app.moderation.text.service;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Savepoint;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Review fix H3: the writes of a decision run inside the caller's transaction (a savepoint), so a write that already holds a connection never needs a
 * second one from the pool. The old REQUIRES_NEW took two connections per write: under load every connection could be held by a request waiting for a
 * second one.
 */
class SpringAtomicTest {

    private final AtomicInteger borrowed = new AtomicInteger();
    private final Connection con = mock(Connection.class);
    private final DataSourceTransactionManager tm;

    SpringAtomicTest() throws Exception {
        DatabaseMetaData md = mock(DatabaseMetaData.class);
        when(md.supportsSavepoints()).thenReturn(true);
        when(con.getMetaData()).thenReturn(md);
        when(con.setSavepoint(any())).thenReturn(mock(Savepoint.class));
        DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenAnswer(i -> {
            borrowed.incrementAndGet();
            return con;
        });
        tm = new DataSourceTransactionManager(ds);
    }

    private TransactionTemplate callerLikeSubmit() {
        TransactionTemplate t = new TransactionTemplate(tm);
        t.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);       // ContentModerationService.submit
        return t;
    }

    @Test
    void theDecisionWritesNeedNoSecondConnection() {
        SpringAtomic atomic = new SpringAtomic(tm);
        int[] ran = {0};
        callerLikeSubmit().executeWithoutResult(s -> atomic.run(() -> ran[0]++));
        assertThat(ran[0]).isEqualTo(1);
        assertThat(borrowed.get()).as("one connection for the request and its decision").isEqualTo(1);
    }

    @Test
    void theOldPropagationWouldHaveNeededTwoWhichIsTheBugThisFixes() {
        TransactionTemplate old = new TransactionTemplate(tm);
        old.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        callerLikeSubmit().executeWithoutResult(s -> old.executeWithoutResult(t -> { }));
        assertThat(borrowed.get()).isEqualTo(2);
    }

    @Test
    void aFailedDecisionWriteRollsBackToItsSavepointAndTheRequestStillCommits() throws Exception {
        SpringAtomic atomic = new SpringAtomic(tm);
        callerLikeSubmit().executeWithoutResult(s -> {
            assertThatThrownBy(() -> atomic.run(() -> {
                throw new IllegalStateException("db blip");
            })).isInstanceOf(IllegalStateException.class);
        });
        verify(con).rollback(any(Savepoint.class));                 // only the inner part was undone
        verify(con).commit();                                       // the caller's transaction was not poisoned
        verify(con, never()).rollback();
        assertThat(borrowed.get()).isEqualTo(1);
    }

    @Test
    void withNoTransactionAroundItStillRunsInOneOfItsOwn() throws Exception {
        SpringAtomic atomic = new SpringAtomic(tm);
        int[] ran = {0};
        atomic.run(() -> ran[0]++);
        assertThat(ran[0]).isEqualTo(1);
        assertThat(borrowed.get()).isEqualTo(1);
        verify(con).commit();
    }
}
