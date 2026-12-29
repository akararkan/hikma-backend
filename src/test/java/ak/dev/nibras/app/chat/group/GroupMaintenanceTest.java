package ak.dev.nibras.app.chat.group;

import ak.dev.nibras.app.chat.realtime.ChatRealtimeBroadcaster;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.chat.repository.ConversationPinRepository;
import ak.dev.nibras.app.media.service.MediaIngestService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GroupMaintenanceTest {

    GroupProperties props = new GroupProperties();
    GroupStore store = mock(GroupStore.class);
    ConversationPinRepository pins = mock(ConversationPinRepository.class);
    ConversationMemberRepository members = mock(ConversationMemberRepository.class);
    ChatRealtimeBroadcaster broadcaster = mock(ChatRealtimeBroadcaster.class);
    ExpiringFilesService files = mock(ExpiringFilesService.class);
    GroupMaintenanceJob job = new GroupMaintenanceJob(props, store, pins, members, broadcaster, files);
    final UUID cid = UUID.randomUUID();

    @Test
    void theFiveMinutePassExpiresInvitationsRemovesExpiredPinsAndSweepsFiles() {
        when(store.expireInvitations()).thenReturn(2);
        when(store.expiredPins(200)).thenReturn(List.of(new GroupStore.ExpiredPin(cid, 11L), new GroupStore.ExpiredPin(cid, 12L)));
        when(pins.deletePin(cid, 11L)).thenReturn(1);
        when(pins.deletePin(cid, 12L)).thenReturn(0);                      // already unpinned by hand: no event
        when(members.findReadableMemberIds(cid)).thenReturn(List.of(UUID.randomUUID()));
        when(files.sweep(200)).thenReturn(3);

        job.everyFiveMinutes();

        verify(store).expireInvitations();
        verify(pins).deletePin(cid, 11L);
        verify(broadcaster, times(1)).broadcast(any(java.util.Collection.class), any());                // only the pin that really went
        verify(files).sweep(200);
    }

    @Test
    void aFailureInOneTaskNeverEscapesTheScheduler() {
        doThrow(new IllegalStateException("db down")).when(store).expireInvitations();
        job.everyFiveMinutes();                                             // must not throw
    }

    @Test
    void theFeatureFlagMakesTheJobsNoOps() {
        props.setEnabled(false);
        job.everyFiveMinutes();
        job.dailyAuditRetention();
        verify(store, never()).expireInvitations();
        verify(store, never()).purgeAudit(any());
        verify(files, never()).sweep(anyInt());
    }

    @Test
    void auditRetentionDefaultsToNinetyDays() {
        job.dailyAuditRetention();
        org.mockito.ArgumentCaptor<LocalDateTime> before = org.mockito.ArgumentCaptor.forClass(LocalDateTime.class);
        verify(store).purgeAudit(before.capture());
        assertThat(before.getValue()).isBetween(LocalDateTime.now().minusDays(91), LocalDateTime.now().minusDays(89));
    }

    @Test
    void aFileThatFailsToDeleteIsNotRetriedForever() {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        MediaIngestService ingest = mock(MediaIngestService.class);
        ExpiringFilesService real = new ExpiringFilesService(jdbc, ingest);
        when(jdbc.query(anyString(), any(org.springframework.jdbc.core.namedparam.SqlParameterSource.class), any(org.springframework.jdbc.core.RowMapper.class)))
                .thenReturn(List.of(new Object[]{1L, "a/key.jpg"}, new Object[]{2L, "b/key.jpg"}));
        doThrow(new IllegalStateException("object already gone")).when(ingest).deleteByStorageKey("a/key.jpg");

        int removed = real.sweep(10);

        assertThat(removed).isEqualTo(1);                                   // the second one still went
        verify(ingest).deleteByStorageKey("b/key.jpg");
        verify(jdbc, times(2)).update(anyString(), any(org.springframework.jdbc.core.namedparam.SqlParameterSource.class));   // BOTH rows cleared
    }
}
