package ak.dev.nibras.app.create;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class CreateAnalyticsTest {

    ObjectMapper json = new ObjectMapper();
    NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    CreateAnalytics analytics = new CreateAnalytics(jdbc, json, new SimpleMeterRegistry());

    @Test
    void onlyTheTwelveSpecEventsAreAccepted() {
        assertThat(CreateAnalytics.NAMES).containsExactlyInAnyOrder("create_hub_opened", "create_flow_started", "create_step_completed",
                "create_flow_abandoned", "layout_options_opened", "layout_option_chosen", "publish_job_created", "publish_job_state",
                "publish_job_failed", "sheet_opened", "sheet_detent_changed", "sheet_dismissed");
        assertThat(analytics.record("create_hub_opened", json.createObjectNode())).isTrue();
        assertThat(analytics.record("my_own_event", json.createObjectNode())).isFalse();
        assertThat(analytics.record(null, (JsonNode) null)).isFalse();
    }

    @Test
    void anUnknownEventIsNeverWritten() {
        analytics.record("not_in_the_list", json.createObjectNode());
        verify(jdbc, never()).update(anyString(), any(SqlParameterSource.class));
    }

    @Test
    void propertiesKeepOnlySmallScalars() throws Exception {
        JsonNode props = json.readTree("{\"kind\":\"POST\",\"items\":4,\"ok\":true,\"nested\":{\"a\":1},\"list\":[1,2],\"bad key\":\"x\","
                + "\"text\":\"" + "x".repeat(200) + "\"}");
        Map<String, Object> clean = CreateAnalytics.sanitize(props);
        assertThat(clean).containsEntry("kind", "POST").containsEntry("items", 4).containsEntry("ok", true);
        assertThat(clean).doesNotContainKeys("nested", "list", "bad key");
        assertThat((String) clean.get("text")).hasSize(40);
    }

    @Test
    void atMostSixPropertiesAreKept() throws Exception {
        JsonNode props = json.readTree("{\"a\":1,\"b\":2,\"c\":3,\"d\":4,\"e\":5,\"f\":6,\"g\":7,\"h\":8}");
        assertThat(CreateAnalytics.sanitize(props)).hasSize(6);
    }

    @Test
    void notAnObjectGivesNoProperties() throws Exception {
        assertThat(CreateAnalytics.sanitize(json.readTree("[1,2]"))).isEmpty();
        assertThat(CreateAnalytics.sanitize(null)).isEmpty();
    }

    @Test
    void longStringsAreCappedSoNoIdentifierOrFileNameCanRideAlong() throws Exception {
        Map<String, Object> clean = CreateAnalytics.sanitize(json.readTree("{\"userId\":\"" + "u".repeat(100) + "\"}"));
        assertThat(((String) clean.get("userId")).length()).isLessThanOrEqualTo(40);
    }
}
