package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.common.exception.AppException;
import org.springframework.http.HttpStatus;

import java.util.Map;

/** The per-feature kill switches (spec §14 stage 8). A switched-off feature answers 404 {@code CHAT_FEATURE_DISABLED}. */
public enum ChatFeature {
    ATTACHMENTS, VOICE, STATIC_LOCATION, LIVE_LOCATION, LINK_PREVIEWS;

    public static final String CODE = "CHAT_FEATURE_DISABLED";

    public boolean on(ChatMediaProperties p) {
        ChatMediaProperties.Flags f = p.getFlags();
        return switch (this) {
            case ATTACHMENTS -> f.isAttachments();
            case VOICE -> f.isVoice();
            case STATIC_LOCATION -> f.isStaticLocation();
            case LIVE_LOCATION -> f.isLiveLocation();
            case LINK_PREVIEWS -> f.isLinkPreviews();
        };
    }

    public void require(ChatMediaProperties p) {
        if (!on(p)) {
            throw new AppException("This feature is not available right now.", HttpStatus.NOT_FOUND, CODE,
                    Map.of("feature", name(), "i18nKey", "chat.feature.disabled"));
        }
    }
}
