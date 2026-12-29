package ak.dev.nibras.app.chat.group;

import ak.dev.nibras.app.chat.dto.GroupSettings;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.enums.SystemEventType;
import ak.dev.nibras.app.chat.service.SystemMessageService;
import ak.dev.nibras.app.common.exception.BadRequestException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The one place a group-settings PATCH is validated, merged, audited and announced — used by both the legacy
 * {@code PATCH /conversations/{id}} and the v2 settings endpoint so they can never disagree. It has no dependency on
 * the conversation service (which calls it), so there is no cycle.
 */
@Component
@RequiredArgsConstructor
public class GroupSettingsApplier {

    private final GroupProperties props;
    private final GroupStore store;
    private final SystemMessageService systemMessages;
    private final ObjectMapper objectMapper;

    /** @return the merged settings to persist; also writes the audit row and one "permissions changed" system message. */
    public GroupSettings apply(Conversation c, UUID actorId, String actorLabel, GroupSettings incoming) {
        GroupSettings before = c.getGroupSettings() == null ? GroupSettings.defaults() : c.getGroupSettings();
        GroupSettings merged = before.mergedWith(incoming);
        Optional<String> bad = GroupRules.validateSettings(merged, props);
        if (bad.isPresent()) throw new BadRequestException("Invalid group setting: " + bad.get());

        Map<String, Object> was = objectMapper.convertValue(before, new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Object>>() {});
        Map<String, Object> now = objectMapper.convertValue(merged, new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Object>>() {});
        Map<String, Object> diff = new LinkedHashMap<>();
        for (String k : new java.util.TreeSet<>(java.util.stream.Stream.concat(was.keySet().stream(), now.keySet().stream()).toList())) {
            Object a = was.get(k), b = now.get(k);
            if (!java.util.Objects.equals(a, b)) diff.put(k, Map.of("from", String.valueOf(a), "to", String.valueOf(b)));
        }
        if (!diff.isEmpty()) {
            try { store.audit(c.getId(), actorId, "SETTINGS_CHANGED", null, objectMapper.writeValueAsString(diff)); }
            catch (Exception ignored) { /* the audit log must never block the change */ }
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("actor", actorLabel);
            systemMessages.write(c.getId(), SystemEventType.PERMISSIONS_CHANGED, actorId,
                    GroupI18n.english("chat.group.permissions_changed", p),
                    GroupI18n.paramsJson("chat.group.permissions_changed", p), null, null);
        }
        return merged;
    }
}
