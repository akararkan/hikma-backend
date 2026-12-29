package ak.dev.nibras.app.create;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * The create flow's analytics (spec section 10): an anonymous aggregate. Names are a fixed allowlist; properties are small
 * scalars (a string up to 40 chars, a number or a boolean), at most 6 of them; there is NO user id, no media content and no
 * free text. Counters go to Micrometer as well.
 */
@Slf4j
@Component
public class CreateAnalytics {

    public static final Set<String> NAMES = Set.of(
            "create_hub_opened", "create_flow_started", "create_step_completed", "create_flow_abandoned", "layout_options_opened",
            "layout_option_chosen", "publish_job_created", "publish_job_state", "publish_job_failed", "sheet_opened",
            "sheet_detent_changed", "sheet_dismissed");

    private static final int MAX_PROPS = 6;
    private static final int MAX_STRING = 40;

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;
    private final MeterRegistry meters;

    public CreateAnalytics(NamedParameterJdbcTemplate jdbc, ObjectMapper json, MeterRegistry meters) {
        this.jdbc = jdbc; this.json = json; this.meters = meters;
    }

    /** @return true when the event was accepted (known name, sane properties) */
    public boolean record(String name, JsonNode props) {
        if (name == null || !NAMES.contains(name)) return false;
        Map<String, Object> clean = sanitize(props);
        try {
            jdbc.update("INSERT INTO create_analytics_events (name, props) VALUES (:n, CAST(:p AS jsonb))",
                    new MapSqlParameterSource("n", name).addValue("p", json.writeValueAsString(clean)));
        } catch (Exception e) {
            log.debug("[CREATE] analytics event {} not stored: {}", name, e.getMessage());
        }
        try { meters.counter("create.event", "name", name).increment(); } catch (RuntimeException ignored) { /* metrics are optional */ }
        return true;
    }

    /** Convenience for server-side events (a job changed state). */
    public void recordMap(String name, Map<String, ?> props) { record(name, (JsonNode) json.valueToTree(props == null ? Map.of() : props)); }

    /** Only small scalar values survive; nested objects, long strings and anything past the cap are dropped. */
    static Map<String, Object> sanitize(JsonNode props) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (props == null || !props.isObject()) return out;
        Iterator<Map.Entry<String, JsonNode>> it = props.fields();
        while (it.hasNext() && out.size() < MAX_PROPS) {
            var e = it.next();
            String k = e.getKey();
            if (k == null || k.isBlank() || k.length() > 32 || !k.matches("[A-Za-z0-9_]+")) continue;
            JsonNode v = e.getValue();
            if (v.isNumber()) out.put(k, v.numberValue());
            else if (v.isBoolean()) out.put(k, v.asBoolean());
            else if (v.isTextual()) out.put(k, v.asText().length() > MAX_STRING ? v.asText().substring(0, MAX_STRING) : v.asText());
        }
        return out;
    }

    public int deleteOlderThan(Instant before) {
        return jdbc.update("DELETE FROM create_analytics_events WHERE created_at < :b", new MapSqlParameterSource("b", Timestamp.from(before)));
    }
}
