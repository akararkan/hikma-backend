package ak.dev.nibras.app.chat.settings;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** PostgreSQL access for {@code chat_user_preferences}. A missing row means "the defaults". */
@Component
public class ChatPreferencesStore {

    private static final TypeReference<Map<String, Map<String, Boolean>>> AUTO = new TypeReference<>() {};

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;

    public ChatPreferencesStore(NamedParameterJdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public Optional<ChatPreferences> find(UUID userId) {
        List<ChatPreferences> l = jdbc.query("SELECT * FROM chat_user_preferences WHERE user_id = :u", new MapSqlParameterSource("u", userId), (rs, i) -> {
            ChatPreferences d = ChatPreferences.defaults();
            Map<String, Map<String, Boolean>> auto = d.autodownload();
            String raw = rs.getString("autodownload");
            if (raw != null && !raw.isBlank()) {
                try { auto = d.with(null, null, null, null, json.readValue(raw, AUTO)).autodownload(); } catch (Exception ignored) { /* keep defaults */ }
            }
            return new ChatPreferences(rs.getString("who_can_add_me"), rs.getBoolean("blur_unknown_media"),
                    rs.getBoolean("link_previews"), rs.getBigDecimal("voice_speed").doubleValue(), auto);
        });
        return l.isEmpty() ? Optional.empty() : Optional.of(l.get(0));
    }

    public void save(UUID userId, ChatPreferences p) {
        String auto;
        try { auto = json.writeValueAsString(p.autodownload()); } catch (Exception e) { throw new IllegalStateException(e); }
        jdbc.update("""
                INSERT INTO chat_user_preferences (user_id, who_can_add_me, blur_unknown_media, link_previews, voice_speed, autodownload, updated_at)
                VALUES (:u, :who, :blur, :lp, :speed, :auto, now())
                ON CONFLICT (user_id) DO UPDATE SET who_can_add_me = EXCLUDED.who_can_add_me, blur_unknown_media = EXCLUDED.blur_unknown_media,
                    link_previews = EXCLUDED.link_previews, voice_speed = EXCLUDED.voice_speed, autodownload = EXCLUDED.autodownload, updated_at = now()
                """, new MapSqlParameterSource("u", userId).addValue("who", p.whoCanAddMe()).addValue("blur", p.blurUnknownMedia())
                .addValue("lp", p.linkPreviews()).addValue("speed", p.voiceSpeed()).addValue("auto", auto));
    }

    /** Of these users, those who switched link previews OFF (missing row = on). */
    public Set<UUID> linkPreviewsOffAmong(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) return Set.of();
        return new HashSet<>(jdbc.queryForList("SELECT user_id FROM chat_user_preferences WHERE user_id IN (:ids) AND link_previews = false",
                new MapSqlParameterSource("ids", ids), UUID.class));
    }
}
