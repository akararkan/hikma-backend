package ak.dev.nibras.app.create.settings;

import ak.dev.nibras.app.common.exception.BadRequestException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Per-user create preferences ({@code GET/PUT /api/v1/settings/create}, docs/create/CREATE_FLOW.md section 5): Wi-Fi-only
 * upload (off by default) and background upload (on) are honored by the client, which can see the network; the frame-mode and
 * download defaults seed new posts. No row means the defaults.
 */
@Service
public class CreatePreferencesService {

    public record Prefs(boolean uploadOnWifiOnly, boolean backgroundUpload, String defaultFrameMode, boolean allowDownloadDefault) {
        public static Prefs defaults() { return new Prefs(false, true, "FIRST", false); }
    }

    public record PrefsUpdate(Boolean uploadOnWifiOnly, Boolean backgroundUpload, String defaultFrameMode, Boolean allowDownloadDefault) { }

    private static final Set<String> FRAME_MODES = Set.of("FIRST", "TALLEST", "SQUARE", "LANDSCAPE");

    private final NamedParameterJdbcTemplate jdbc;

    public CreatePreferencesService(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Prefs get(UUID userId) {
        return jdbc.query("SELECT upload_wifi_only, background_upload, default_frame_mode, allow_download_default FROM user_create_preferences WHERE user_id = :u",
                new MapSqlParameterSource("u", userId), (rs, i) -> new Prefs(rs.getBoolean(1), rs.getBoolean(2), rs.getString(3), rs.getBoolean(4)))
                .stream().findFirst().orElse(Prefs.defaults());
    }

    public Prefs put(UUID userId, PrefsUpdate u) {
        Prefs cur = get(userId);
        String frame = cur.defaultFrameMode();
        if (u != null && u.defaultFrameMode() != null) {
            frame = u.defaultFrameMode().trim().toUpperCase(Locale.ROOT);
            if (!FRAME_MODES.contains(frame)) throw new BadRequestException("The frame mode is FIRST, TALLEST, SQUARE or LANDSCAPE.", "LAYOUT_INVALID");
        }
        Prefs next = new Prefs(u != null && u.uploadOnWifiOnly() != null ? u.uploadOnWifiOnly() : cur.uploadOnWifiOnly(),
                u != null && u.backgroundUpload() != null ? u.backgroundUpload() : cur.backgroundUpload(), frame,
                u != null && u.allowDownloadDefault() != null ? u.allowDownloadDefault() : cur.allowDownloadDefault());
        jdbc.update("""
                INSERT INTO user_create_preferences (user_id, upload_wifi_only, background_upload, default_frame_mode, allow_download_default, updated_at)
                VALUES (:u, :w, :b, :f, :d, now())
                ON CONFLICT (user_id) DO UPDATE SET upload_wifi_only = :w, background_upload = :b, default_frame_mode = :f,
                       allow_download_default = :d, updated_at = now()
                """, new MapSqlParameterSource("u", userId).addValue("w", next.uploadOnWifiOnly()).addValue("b", next.backgroundUpload())
                .addValue("f", next.defaultFrameMode()).addValue("d", next.allowDownloadDefault()));
        return next;
    }

    public void erase(UUID userId) {
        jdbc.update("DELETE FROM user_create_preferences WHERE user_id = :u", new MapSqlParameterSource("u", userId));
    }
}
