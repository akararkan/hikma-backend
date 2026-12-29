package ak.dev.nibras.app.create;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** {@code POST /api/v1/create/analytics}: the client's create-flow events (docs/create/CREATE_FLOW.md section 8). Anonymous aggregate. */
@RestController
@RequestMapping("/api/v1/create")
public class CreateAnalyticsController {

    private static final int MAX_EVENTS = 50;

    private final CreateAnalytics analytics;
    private final CreateProperties props;

    public CreateAnalyticsController(CreateAnalytics analytics, CreateProperties props) { this.analytics = analytics; this.props = props; }

    @PostMapping("/analytics")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Integer> ingest(@RequestBody JsonNode body) {
        if (!props.isEnabled()) return Map.of("accepted", 0, "rejected", 0);
        int accepted = 0, rejected = 0;
        JsonNode events = body == null ? null : body.get("events");
        if (events != null && events.isArray()) {
            int seen = 0;
            for (JsonNode e : events) {
                if (seen++ >= MAX_EVENTS) { rejected++; continue; }
                if (e != null && e.hasNonNull("name") && analytics.record(e.get("name").asText(), e.get("props"))) accepted++;
                else rejected++;
            }
        }
        return Map.of("accepted", accepted, "rejected", rejected);
    }
}
