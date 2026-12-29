package ak.dev.nibras.app.signup.contacts;

import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.suggestions.api.SuggestionDtos;
import ak.dev.nibras.app.user.entity.User;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Contact discovery (docs/signup/API.md). Always the caller's own data. Bodies are never logged. */
@Validated
@RestController
@RequestMapping("/api/v1/me/contacts")
@RequiredArgsConstructor
public class ContactController {

    private final ContactService service;

    public record ConsentRequest(boolean syncEnabled, boolean notifyJoined, String discoverableBy) {}
    public record MatchRequest(@Size(max = 500) List<@Size(max = 20) String> numbers, Integer offset, Boolean storeEdges) {}
    public record EdgesRequest(@Size(max = 500) List<@Size(max = 20) String> numbers) {}
    public record LookupRequest(@Size(max = 40) String phone, @Size(max = 8) String region) {}

    @GetMapping("/status")
    public ContactService.Status status(@AuthenticationPrincipal User user) {
        return service.status(me(user));
    }

    @PutMapping("/consent")
    public Map<String, Object> consent(@Valid @RequestBody ConsentRequest body, @AuthenticationPrincipal User user) {
        service.consent(me(user), body.syncEnabled(), body.notifyJoined(), body.discoverableBy());
        return Map.of("ok", true);
    }

    @PostMapping("/match")
    public Map<String, Object> match(@Valid @RequestBody MatchRequest body, @AuthenticationPrincipal User user) {
        ContactService.MatchResult r = service.match(me(user), body.numbers(), body.offset() == null ? 0 : Math.max(0, body.offset()),
                Boolean.TRUE.equals(body.storeEdges()));
        return Map.of("matches", r.matches(), "allowed", r.allowed(), "why", r.why());
    }

    @PutMapping("/edges")
    public Map<String, Object> edges(@Valid @RequestBody EdgesRequest body, @AuthenticationPrincipal User user) {
        return Map.of("stored", service.storeEdges(me(user), body.numbers()));
    }

    @PostMapping("/lookup")
    public Map<String, Object> lookup(@Valid @RequestBody LookupRequest body, @AuthenticationPrincipal User user) {
        List<SuggestionDtos.Account> found = service.lookup(me(user), body.phone(), body.region() == null ? "IQ" : body.region());
        return Map.of("message", found.isEmpty() ? "We couldn't find anyone you can follow with that number." : "Found someone you may know.", "results", found);
    }

    @DeleteMapping
    public Map<String, Object> disconnect(@AuthenticationPrincipal User user) {
        return Map.of("edgesDeleted", service.disconnect(me(user)));
    }

    private static UUID me(User user) {
        if (user == null) throw new UnauthorizedException("Sign in to find people you know.");
        return user.getId();
    }
}
