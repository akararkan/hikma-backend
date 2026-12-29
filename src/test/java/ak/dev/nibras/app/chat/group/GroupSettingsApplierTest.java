package ak.dev.nibras.app.chat.group;

import ak.dev.nibras.app.chat.dto.GroupSettings;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.enums.ConversationType;
import ak.dev.nibras.app.chat.enums.MemberScope;
import ak.dev.nibras.app.chat.enums.SystemEventType;
import ak.dev.nibras.app.chat.service.SystemMessageService;
import ak.dev.nibras.app.common.exception.BadRequestException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class GroupSettingsApplierTest {

    GroupProperties props = new GroupProperties();
    GroupStore store = mock(GroupStore.class);
    SystemMessageService system = mock(SystemMessageService.class);
    GroupSettingsApplier applier;
    final UUID cid = UUID.randomUUID(), actor = UUID.randomUUID();
    Conversation group;

    @BeforeEach
    void setUp() {
        applier = new GroupSettingsApplier(props, store, system, new ObjectMapper());
        group = Conversation.builder().id(cid).type(ConversationType.GROUP).groupSettings(GroupSettings.defaults()).build();
    }

    @Test
    void aRealChangeIsAuditedAnnouncedOnceAndMerged() {
        GroupSettings in = GroupSettings.builder().slowModeSeconds(30).sendMode(MemberScope.ADMINS_ONLY).build();
        in.setWhoCanSendLinks(MemberScope.ADMINS_ONLY);

        GroupSettings out = applier.apply(group, actor, "@aram", in);

        assertThat(out.getSlowModeSeconds()).isEqualTo(30);
        assertThat(out.isAnnouncementMode()).isTrue();
        assertThat(out.effSendLinks()).isEqualTo(MemberScope.ADMINS_ONLY);
        ArgumentCaptor<String> details = ArgumentCaptor.forClass(String.class);
        verify(store).audit(eq(cid), eq(actor), eq("SETTINGS_CHANGED"), any(), details.capture());
        assertThat(details.getValue()).contains("slowModeSeconds").contains("sendMode").contains("whoCanSendLinks");   // what changed, from/to — never content
        verify(system).write(eq(cid), eq(SystemEventType.PERMISSIONS_CHANGED), eq(actor), anyString(), anyString(), any(), any());
    }

    @Test
    void savingTheSameSettingsAgainSaysNothingAndWritesNoAudit() {
        GroupSettings same = GroupSettings.defaults();
        applier.apply(group, actor, "@aram", same);
        verify(store, never()).audit(any(), any(), anyString(), any(), anyString());
        verify(system, never()).write(any(), any(), any(), anyString(), anyString(), any(), any());
    }

    @Test
    void anUnsupportedSlowModeIsRejectedBeforeAnythingIsWritten() {
        GroupSettings in = GroupSettings.builder().slowModeSeconds(45).build();
        assertThatThrownBy(() -> applier.apply(group, actor, "@aram", in))
                .isInstanceOf(BadRequestException.class).hasMessageContaining("SLOW_MODE_VALUE");
        verify(store, never()).audit(any(), any(), anyString(), any(), anyString());
        verify(system, never()).write(any(), any(), any(), anyString(), anyString(), any(), any());
        assertThat(group.getGroupSettings().getSlowModeSeconds()).isZero();                                   // untouched
    }

    @Test
    void anOldClientPatchKeepsTheNewKnobs() {
        GroupSettings current = GroupSettings.defaults();
        current.setRequireJoinApproval(true);
        current.setWhoCanSendMedia(MemberScope.ADMINS_ONLY);
        group.setGroupSettings(current);
        GroupSettings out = applier.apply(group, actor, "@aram", GroupSettings.builder().slowModeSeconds(10).build());
        assertThat(out.effRequireJoinApproval()).isTrue();
        assertThat(out.effSendMedia()).isEqualTo(MemberScope.ADMINS_ONLY);
    }

    @Test
    void anAuditFailureNeverBlocksTheChange() {
        org.mockito.Mockito.doThrow(new IllegalStateException("db hiccup")).when(store).audit(any(), any(), anyString(), any(), anyString());
        GroupSettings out = applier.apply(group, actor, "@aram", GroupSettings.builder().slowModeSeconds(60).build());
        assertThat(out.getSlowModeSeconds()).isEqualTo(60);
    }
}
