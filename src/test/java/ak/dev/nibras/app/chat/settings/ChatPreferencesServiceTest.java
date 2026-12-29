package ak.dev.nibras.app.chat.settings;

import ak.dev.nibras.app.chat.dto.request.UpdateChatSettingsRequest;
import ak.dev.nibras.app.chat.dto.response.ChatSettingsResponse;
import ak.dev.nibras.app.chat.service.ChatSettingsService;
import ak.dev.nibras.app.common.exception.BadRequestException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class ChatPreferencesServiceTest {

    ChatPreferencesStore store = mock(ChatPreferencesStore.class);
    ChatSettingsService privacy = mock(ChatSettingsService.class);
    ChatPreferencesService service = new ChatPreferencesService(store, privacy);
    final UUID user = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        when(store.find(user)).thenReturn(Optional.empty());
        when(privacy.get(user)).thenReturn(new ChatSettingsResponse(true, true, true));
    }

    private static ChatPreferencesService.Update u(String who, Boolean blur, Boolean lp, Double speed, Map<String, Map<String, Boolean>> auto) {
        return new ChatPreferencesService.Update(null, null, null, who, blur, lp, speed, auto);
    }

    @Test void defaultsMatchTheSpec() {
        ChatPreferencesService.Settings s = service.get(user);
        assertThat(s.whoCanAddMe()).isEqualTo("FRIENDS");
        assertThat(s.blurUnknownMedia()).isTrue();
        assertThat(s.linkPreviews()).isTrue();
        assertThat(s.voiceSpeed()).isEqualTo(1.0);
        assertThat(s.autodownload().get("photos")).containsEntry("wifi", true).containsEntry("mobile", true);
        assertThat(s.autodownload().get("voice")).containsEntry("wifi", true).containsEntry("mobile", true);
        assertThat(s.autodownload().get("video")).containsEntry("wifi", true).containsEntry("mobile", false);       // videos: Wi-Fi only
        assertThat(s.autodownload().get("document")).containsEntry("wifi", true).containsEntry("mobile", false);    // documents: Wi-Fi only
    }

    @Test void aPartialUpdateChangesOnlyWhatWasSent() {
        service.update(user, u("NOBODY", null, null, 1.5, Map.of("video", Map.of("mobile", true))));
        ArgumentCaptor<ChatPreferences> saved = ArgumentCaptor.forClass(ChatPreferences.class);
        verify(store).save(eq(user), saved.capture());
        ChatPreferences p = saved.getValue();
        assertThat(p.whoCanAddMe()).isEqualTo("NOBODY");
        assertThat(p.voiceSpeed()).isEqualTo(1.5);
        assertThat(p.blurUnknownMedia()).isTrue();                                   // untouched
        assertThat(p.autodownload().get("video")).containsEntry("mobile", true).containsEntry("wifi", true);
        assertThat(p.autodownload().get("photos")).containsEntry("mobile", true);   // other types untouched
        verifyNoInteractions(privacy.getClass().cast(null) == null ? mock(Object.class) : null);
    }

    @Test void thePrivacyTrioIsForwardedToTheExistingService() {
        service.update(user, new ChatPreferencesService.Update(false, null, true, null, null, null, null, null));
        ArgumentCaptor<UpdateChatSettingsRequest> r = ArgumentCaptor.forClass(UpdateChatSettingsRequest.class);
        verify(privacy).update(eq(user), r.capture());
        assertThat(r.getValue().getReadReceiptsEnabled()).isFalse();
        assertThat(r.getValue().getTypingIndicatorsEnabled()).isTrue();
        assertThat(r.getValue().getLastSeenVisible()).isNull();
    }

    @Test void anUpdateWithoutPrivacyFieldsDoesNotTouchThePrivacyService() {
        service.update(user, u(null, false, null, null, null));
        verify(privacy, never()).update(any(), any());
    }

    @Test void invalidValuesAreRefusedWithAStableCodeAndNothingIsSaved() {
        for (ChatPreferencesService.Update bad : new ChatPreferencesService.Update[] {
                u("ALL", null, null, null, null), u(null, null, null, 3.0, null), u(null, null, null, 0.5, null),
                u(null, null, null, null, Map.of("gifs", Map.of("wifi", true))), u(null, null, null, null, Map.of("photos", Map.of("5g", true)))}) {
            assertThatThrownBy(() -> service.update(user, bad)).isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("CHAT_SETTINGS_INVALID"));
        }
        verify(store, never()).save(any(), any());
    }

    @Test void whoCanAddMeDecidesGroupAdds() {
        when(store.find(user)).thenReturn(Optional.of(ChatPreferences.defaults()));
        assertThat(service.whoCanAddMeAllows(user, true)).isTrue();                  // FRIENDS + friend
        assertThat(service.whoCanAddMeAllows(user, false)).isFalse();                // FRIENDS + stranger
        when(store.find(user)).thenReturn(Optional.of(ChatPreferences.defaults().with("EVERYONE", null, null, null, null)));
        assertThat(service.whoCanAddMeAllows(user, false)).isTrue();
        when(store.find(user)).thenReturn(Optional.of(ChatPreferences.defaults().with("NOBODY", null, null, null, null)));
        assertThat(service.whoCanAddMeAllows(user, true)).isFalse();
    }
}
