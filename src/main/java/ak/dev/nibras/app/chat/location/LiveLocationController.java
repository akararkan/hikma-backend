package ak.dev.nibras.app.chat.location;

import ak.dev.nibras.app.chat.attachments.ChatFeature;
import ak.dev.nibras.app.chat.attachments.ChatMediaProperties;
import ak.dev.nibras.app.chat.dto.request.LocationDto;
import ak.dev.nibras.app.chat.dto.request.SendMessageRequest;
import ak.dev.nibras.app.chat.dto.response.MessageResponse;
import ak.dev.nibras.app.chat.enums.MessageType;
import ak.dev.nibras.app.chat.service.MessageService;
import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.common.messages.ChatMessages;
import ak.dev.nibras.app.user.entity.User;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Static pins and live location (docs/chat/CHAT_MEDIA_LOCATION.md). Coordinates are never logged here or below. */
@RestController
@RequestMapping("/api/v1/chat")
@RequiredArgsConstructor
public class LiveLocationController {

    private final LiveLocationService live;
    private final MessageService messages;
    private final ChatMediaProperties props;

    public record StaticLocationRequest(@NotBlank @Size(max = 64) String clientNonce, Double latitude, Double longitude,
                                        Double accuracyMeters, Boolean approximate, Boolean mocked,
                                        @Size(max = 120) String name, @Size(max = 200) String address,
                                        @Size(max = 1024) String caption) {}

    public record ExtendRequest(Integer durationSeconds) {}

    /** Send current location: one pin, sent once. */
    @PostMapping("/conversations/{id}/locations")
    public ResponseEntity<MessageResponse> sendStatic(@PathVariable UUID id, @Valid @RequestBody StaticLocationRequest req,
                                                      @AuthenticationPrincipal User user) {
        ChatFeature.STATIC_LOCATION.require(props);
        LocationDto dto = new LocationDto();
        dto.setLatitude(req.latitude());
        dto.setLongitude(req.longitude());
        dto.setAccuracyMeters(req.accuracyMeters());
        dto.setApproximate(req.approximate());
        dto.setMocked(req.mocked());
        dto.setName(req.name());
        dto.setAddress(req.address());
        SendMessageRequest send = new SendMessageRequest();
        send.setClientNonce(req.clientNonce());
        send.setType(MessageType.LOCATION);
        send.setBody(TextHygiene.clean(req.caption(), props.getLimits().getCaptionMaxChars()));
        send.setLocation(dto);                       // MessageService normalises it (LocationPayloads.prepareStatic)
        return ResponseEntity.status(HttpStatus.CREATED).body(messages.send(id, requireId(user), send));
    }

    /** Share live location. 409 LIVE_LOCATION_ALREADY_ACTIVE if one is running in this chat. */
    @PostMapping("/conversations/{id}/live-locations")
    public ResponseEntity<LiveLocationView> start(@PathVariable UUID id, @RequestBody LiveLocationService.StartRequest req,
                                                  @AuthenticationPrincipal User user) {
        return ResponseEntity.status(HttpStatus.CREATED).body(live.start(requireId(user), id, req));
    }

    /** Position update. 429 LIVE_LOCATION_TOO_FAST (< 10 s), 410 LIVE_LOCATION_ENDED; 200 with accepted=false when dropped. */
    @PutMapping("/live-locations/{sessionId}")
    public LiveLocationService.UpdateResult update(@PathVariable UUID sessionId, @RequestBody LiveLocationService.UpdateRequest req,
                                                   @AuthenticationPrincipal User user) {
        return live.update(requireId(user), sessionId, req);
    }

    @PostMapping("/live-locations/{sessionId}/extend")
    public LiveLocationView extend(@PathVariable UUID sessionId, @RequestBody(required = false) ExtendRequest req,
                                   @AuthenticationPrincipal User user) {
        return live.extend(requireId(user), sessionId, req == null ? null : req.durationSeconds());
    }

    @DeleteMapping("/live-locations/{sessionId}")
    public ResponseEntity<Void> stop(@PathVariable UUID sessionId, @AuthenticationPrincipal User user) {
        live.stop(requireId(user), sessionId);
        return ResponseEntity.noContent().build();
    }

    /** The device lost the location permission: every share of the caller ends with reason PERMISSION_LOST. */
    @PostMapping("/live-locations/permission-lost")
    public Map<String, Integer> permissionLost(@AuthenticationPrincipal User user) {
        return Map.of("stopped", live.endAll(requireId(user), "PERMISSION_LOST"));
    }

    @PostMapping("/live-locations/stop-all")
    public Map<String, Integer> stopAll(@AuthenticationPrincipal User user) {
        return Map.of("stopped", live.stopAll(requireId(user)));
    }

    /** The settings screen: every share the caller has running. */
    @GetMapping("/live-locations/active")
    public List<LiveLocationView> active(@AuthenticationPrincipal User user) {
        return live.active(requireId(user));
    }

    /** A viewer opens the map: latest position + registers for pushes (call again every ~30 s while open). */
    @GetMapping("/live-locations/{sessionId}")
    public LiveLocationView watch(@PathVariable UUID sessionId, @AuthenticationPrincipal User user) {
        return live.watch(requireId(user), sessionId);
    }

    private static UUID requireId(User user) {
        if (user == null) throw new UnauthorizedException(ChatMessages.AUTH_REQUIRED_MSG);
        return user.getId();
    }
}
