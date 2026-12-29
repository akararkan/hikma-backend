package ak.dev.nibras.app.chat.settings;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * The chat preferences of spec §2.7 (beside the existing read-receipt / last-seen / typing trio, which stay in
 * {@code chat_user_settings}). Immutable; {@link #defaults()} are the spec's: photos and voice auto-download on both
 * networks, videos and documents on Wi-Fi only; friends-only group adds; blur media from strangers; previews on; 1x.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ChatPreferences(String whoCanAddMe, boolean blurUnknownMedia, boolean linkPreviews, double voiceSpeed,
                              Map<String, Map<String, Boolean>> autodownload) {

    public static final Set<String> WHO_CAN_ADD = Set.of("EVERYONE", "FRIENDS", "NOBODY");
    public static final Set<Double> SPEEDS = Set.of(1.0, 1.5, 2.0);
    public static final Set<String> MEDIA_TYPES = Set.of("photos", "voice", "video", "document");
    public static final Set<String> NETWORKS = Set.of("wifi", "mobile");

    public static ChatPreferences defaults() {
        Map<String, Map<String, Boolean>> a = new LinkedHashMap<>();
        a.put("photos", net(true, true));
        a.put("voice", net(true, true));
        a.put("video", net(true, false));
        a.put("document", net(true, false));
        return new ChatPreferences("FRIENDS", true, true, 1.0, a);
    }

    private static Map<String, Boolean> net(boolean wifi, boolean mobile) {
        Map<String, Boolean> m = new LinkedHashMap<>();
        m.put("wifi", wifi);
        m.put("mobile", mobile);
        return m;
    }

    /** Applies a partial update; unknown keys and values are ignored by the caller's validation first. */
    public ChatPreferences with(String who, Boolean blur, Boolean previews, Double speed, Map<String, Map<String, Boolean>> auto) {
        Map<String, Map<String, Boolean>> merged = new LinkedHashMap<>();
        autodownload.forEach((k, v) -> merged.put(k, new LinkedHashMap<>(v)));
        if (auto != null) auto.forEach((type, nets) -> nets.forEach((n, on) -> merged.computeIfAbsent(type, t -> new LinkedHashMap<>()).put(n, on)));
        return new ChatPreferences(who != null ? who : whoCanAddMe, blur != null ? blur : blurUnknownMedia,
                previews != null ? previews : linkPreviews, speed != null ? speed : voiceSpeed, merged);
    }
}
