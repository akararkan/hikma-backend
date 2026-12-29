package ak.dev.nibras.app.create.draft;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.create.CreateProperties;
import ak.dev.nibras.app.security.SecurityUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

/** Drafts (docs/create/CREATE_FLOW.md section 3). The caller's own drafts only; someone else's id is a plain 404. */
@RestController
@RequestMapping("/api/v1/drafts")
@PreAuthorize("isAuthenticated()")
public class DraftController {

    private final DraftService drafts;
    private final CreateProperties props;

    public DraftController(DraftService drafts, CreateProperties props) { this.drafts = drafts; this.props = props; }

    private UUID me() {
        UUID id = SecurityUtils.getCurrentUserId().orElseThrow(() -> new UnauthorizedException("Sign in to continue.", "AUTH_REQUIRED"));
        if (!props.isEnabled()) throw new AppException("The create flow is switched off.", HttpStatus.NOT_FOUND, "CREATE_DISABLED");
        return id;
    }

    @PutMapping("/{id}")
    public DraftService.DraftView put(@PathVariable UUID id, @RequestBody DraftService.DraftBody body) { return drafts.put(me(), id, body); }

    @GetMapping
    public DraftService.DraftPage list(@RequestParam(value = "kind", required = false) String kind,
                                       @RequestParam(value = "cursor", required = false) String cursor,
                                       @RequestParam(value = "limit", defaultValue = "20") int limit) {
        return drafts.list(me(), kind, cursor, limit);
    }

    @GetMapping("/{id}")
    public DraftService.DraftView get(@PathVariable UUID id) { return drafts.get(me(), id); }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable UUID id) {
        drafts.delete(me(), id);
        return ResponseEntity.noContent().build();
    }

    /** {@code DELETE /api/v1/drafts?all=true}: discard everything (logout "discard"). */
    @DeleteMapping
    public Map<String, Integer> deleteAll(@RequestParam(value = "all", defaultValue = "false") boolean all) {
        UUID u = me();
        if (!all) throw new AppException("Add ?all=true to delete every draft.", HttpStatus.BAD_REQUEST, "INVALID_ITEMS");
        return Map.of("deleted", drafts.deleteAll(u));
    }
}
