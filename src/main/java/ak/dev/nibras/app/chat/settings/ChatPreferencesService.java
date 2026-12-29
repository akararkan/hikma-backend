package ak.dev.nibras.app.chat.settings;

import ak.dev.nibras.app.chat.dto.request.UpdateChatSettingsRequest;
import ak.dev.nibras.app.chat.dto.response.ChatSettingsResponse;
import ak.dev.nibras.app.chat.service.ChatSettingsService;
import ak.dev.nibras.app.common.exception.BadRequestException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.UUID;

/**
 * {@code GET/PUT /api/v1/chat/settings} (spec §2.7): the union of the existing privacy trio and the new
 * preferences. The old {@code /api/v1/messaging/settings} endpoints keep working untouched.
 */
@Service
@RequiredArgsConstructor
public class ChatPreferencesService {

    private final ChatPreferencesStore store;
    private final ChatSettingsService privacy;

    /** Partial update: any null field is left as it is. */
    public record Update(Boolean readReceiptsEnabled, Boolean lastSeenVisible, Boolean typingIndicatorsEnabled,
                         String whoCanAddMe, Boolean blurUnknownMedia, Boolean linkPreviews, Double voiceSpeed,
                         Map<String, Map<String, Boolean>> autodownload) {}

    public record Settings(boolean readReceiptsEnabled, boolean lastSeenVisible, boolean typingIndicatorsEnabled,
                           String whoCanAddMe, boolean blurUnknownMedia, boolean linkPreviews, double voiceSpeed,
                           Map<String, Map<String, Boolean>> autodownload) {}

    public ChatPreferences preferences(UUID userId) {
        return store.find(userId).orElseGet(ChatPreferences::defaults);
    }

    public boolean whoCanAddMeAllows(UUID userId, boolean inviterIsFriend) {
        return switch (preferences(userId).whoCanAddMe()) {
            case "EVERYONE" -> true;
            case "FRIENDS" -> inviterIsFriend;
            default -> false;
        };
    }

    public Settings get(UUID userId) {
        return merge(privacy.get(userId), preferences(userId));
    }

    public Settings update(UUID userId, Update u) {
        validate(u);
        if (u.readReceiptsEnabled() != null || u.lastSeenVisible() != null || u.typingIndicatorsEnabled() != null) {
            UpdateChatSettingsRequest r = new UpdateChatSettingsRequest();
            r.setReadReceiptsEnabled(u.readReceiptsEnabled());
            r.setLastSeenVisible(u.lastSeenVisible());
            r.setTypingIndicatorsEnabled(u.typingIndicatorsEnabled());
            privacy.update(userId, r);
        }
        ChatPreferences next = preferences(userId).with(u.whoCanAddMe(), u.blurUnknownMedia(), u.linkPreviews(), u.voiceSpeed(), u.autodownload());
        store.save(userId, next);
        return get(userId);
    }

    private static Settings merge(ChatSettingsResponse p, ChatPreferences c) {
        return new Settings(p.readReceiptsEnabled(), p.lastSeenVisible(), p.typingIndicatorsEnabled(),
                c.whoCanAddMe(), c.blurUnknownMedia(), c.linkPreviews(), c.voiceSpeed(), c.autodownload());
    }

    static void validate(Update u) {
        if (u.whoCanAddMe() != null && !ChatPreferences.WHO_CAN_ADD.contains(u.whoCanAddMe())) {
            throw new BadRequestException("whoCanAddMe must be EVERYONE, FRIENDS or NOBODY.", "CHAT_SETTINGS_INVALID", Map.of("field", "whoCanAddMe"));
        }
        if (u.voiceSpeed() != null && !ChatPreferences.SPEEDS.contains(u.voiceSpeed())) {
            throw new BadRequestException("voiceSpeed must be 1, 1.5 or 2.", "CHAT_SETTINGS_INVALID", Map.of("field", "voiceSpeed"));
        }
        if (u.autodownload() != null) {
            u.autodownload().forEach((type, nets) -> {
                if (!ChatPreferences.MEDIA_TYPES.contains(type)) {
                    throw new BadRequestException("Unknown auto-download type.", "CHAT_SETTINGS_INVALID", Map.of("field", "autodownload." + type));
                }
                if (nets == null) throw new BadRequestException("Invalid auto-download value.", "CHAT_SETTINGS_INVALID", Map.of("field", "autodownload." + type));
                nets.forEach((n, on) -> {
                    if (!ChatPreferences.NETWORKS.contains(n) || on == null) {
                        throw new BadRequestException("Unknown network.", "CHAT_SETTINGS_INVALID", Map.of("field", "autodownload." + type + "." + n));
                    }
                });
            });
        }
    }
}
