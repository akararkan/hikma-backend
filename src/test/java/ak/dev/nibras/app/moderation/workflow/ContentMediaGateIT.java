package ak.dev.nibras.app.moderation.workflow;

import ak.dev.nibras.app.moderation.entity.ModerationCase;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.enums.ModerationStatus;
import ak.dev.nibras.app.moderation.repository.ModerationCaseRepository;
import ak.dev.nibras.app.moderation.safety.MediaHoldService;
import ak.dev.nibras.app.moderation.service.ModerationApplier;
import ak.dev.nibras.app.moderation.service.ModerationApplierRegistry;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The research / answer media hold on the LOCAL database in a rolled-back transaction (the waits table is created inside it
 * when migration 021 is not applied yet). The hold decisions are mocked; the SQL is real.
 */
class ContentMediaGateIT {

    DataSourceTransactionManager tm;
    TransactionStatus tx;
    NamedParameterJdbcTemplate jdbc;
    WorkflowProperties props;
    MediaHoldService holds;
    ModerationCaseRepository cases;
    ModerationApplier applier;
    ContentMediaGate gate;
    final Set<UUID> blocked = new HashSet<>();
    final UUID paper = UUID.randomUUID();
    final UUID a1 = UUID.randomUUID();
    final UUID a2 = UUID.randomUUID();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void open() {
        try {
            DriverManagerDataSource ds = new DriverManagerDataSource(
                    System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/irc"),
                    System.getenv().getOrDefault("DB_USERNAME", "khi"), System.getenv().getOrDefault("DB_PASSWORD", ""));
            ds.getConnection().close();
            tm = new DataSourceTransactionManager(ds);
            jdbc = new NamedParameterJdbcTemplate(ds);
            tx = tm.getTransaction(new DefaultTransactionDefinition());
            jdbc.getJdbcTemplate().execute("""
                    CREATE TABLE IF NOT EXISTS moderation_content_waits (entity_type varchar(32) NOT NULL, entity_ref varchar(64) NOT NULL,
                      asset_id uuid NOT NULL, created_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (entity_type, entity_ref, asset_id))""");
        } catch (java.sql.SQLException | org.springframework.jdbc.CannotGetJdbcConnectionException e) {
            Assumptions.abort("no local database: " + e.getMessage());
        }
        props = new WorkflowProperties();
        props.setMode(WorkflowMode.ENFORCE);
        holds = mock(MediaHoldService.class);
        when(holds.isAssetBlocked(any())).thenAnswer(i -> blocked.contains((UUID) i.getArgument(0)));
        cases = mock(ModerationCaseRepository.class);
        when(cases.findFirstByEntityTypeAndEntityRefOrderByRevisionDesc(any(), any())).thenReturn(Optional.empty());
        applier = mock(ModerationApplier.class);
        ModerationApplierRegistry registry = mock(ModerationApplierRegistry.class);
        when(registry.forType(any())).thenReturn(Optional.of(applier));
        ObjectProvider<ModerationApplierRegistry> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(registry);
        gate = new ContentMediaGate(props, holds, jdbc, provider, cases);
    }

    @AfterEach
    void rollback() { if (tx != null) tm.rollback(tx); }

    @Test void heldUntilEveryFileIsApprovedThenReleasedOnceThroughTheApplier() {
        blocked.addAll(List.of(a1, a2));
        gate.registerWaits(ModeratedEntityType.RESEARCH, paper, List.of(a1, a2));
        assertThat(gate.hasWaits(ModeratedEntityType.RESEARCH, paper.toString())).isTrue();
        verify(applier, never()).onApproved(any());

        blocked.remove(a1);
        gate.onAssetApproved(a1);
        verify(applier, never()).onApproved(any());          // still waiting for a2

        blocked.remove(a2);
        gate.onAssetApproved(a2);
        ArgumentCaptor<ModerationCase> c = ArgumentCaptor.forClass(ModerationCase.class);
        verify(applier, times(1)).onApproved(c.capture());
        assertThat(c.getValue().getEntityType()).isEqualTo(ModeratedEntityType.RESEARCH);
        assertThat(c.getValue().getEntityRef()).isEqualTo(paper.toString());
        assertThat(gate.hasWaits(ModeratedEntityType.RESEARCH, paper.toString())).isFalse();

        gate.onAssetApproved(a2);                             // a duplicate event does nothing
        verify(applier, times(1)).onApproved(any());
    }

    @Test void aRejectedFileRejectsTheItem() {
        blocked.addAll(List.of(a1, a2));
        UUID answer = UUID.randomUUID();
        gate.registerWaits(ModeratedEntityType.QNA_ANSWER, answer, List.of(a1, a2));
        gate.onAssetRejected(a2);
        verify(applier).onRejected(argThat(c -> c.getEntityType() == ModeratedEntityType.QNA_ANSWER && c.getEntityRef().equals(answer.toString())));
        assertThat(gate.hasWaits(ModeratedEntityType.QNA_ANSWER, answer.toString())).isFalse();
        verify(applier, never()).onApproved(any());
    }

    @Test void textModerationStillHoldingMeansNoRelease() {
        ModerationCase held = ModerationCase.builder().entityType(ModeratedEntityType.RESEARCH).entityRef(paper.toString()).status(ModerationStatus.IN_REVIEW).build();
        when(cases.findFirstByEntityTypeAndEntityRefOrderByRevisionDesc(eq(ModeratedEntityType.RESEARCH), eq(paper.toString()))).thenReturn(Optional.of(held));
        blocked.add(a1);
        gate.registerWaits(ModeratedEntityType.RESEARCH, paper, List.of(a1));
        blocked.clear();
        gate.onAssetApproved(a1);
        verify(applier, never()).onApproved(any());           // the text verdict's applier call will publish it
    }

    @Test void anAssetApprovedMeanwhileDoesNotStrandTheItem() {
        gate.registerWaits(ModeratedEntityType.RESEARCH, paper, List.of(a1));   // a1 not blocked any more by the time we record it
        verify(applier).onApproved(any());
        assertThat(gate.reconcileAll(10)).isZero();
    }

    @Test void onlyEnforcingHoldsAndRefsAreParsed() {
        blocked.add(a1);
        String url = "https://cdn.example/media/" + a1 + "/feed.webp";
        String key = "images/" + a2 + "/v1/medium.webp";
        assertThat(ContentMediaGate.assetsOf(Arrays.asList(url, key, null, "", a1.toString(), "not-a-key"))).containsExactly(a1, a2);
        assertThat(gate.unapproved(List.of(url, key))).containsExactly(a1);
        props.setMode(WorkflowMode.SHADOW);
        assertThat(gate.unapproved(List.of(url))).isEmpty();
        assertThat(gate.unapprovedForResearch(paper, url)).isEmpty();
        props.setMode(WorkflowMode.ENFORCE);
        assertThat(gate.unapprovedForResearch(paper, url)).containsExactly(a1);   // research_media query runs on the real schema
    }
}
