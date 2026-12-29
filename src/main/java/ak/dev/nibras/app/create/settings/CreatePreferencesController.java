package ak.dev.nibras.app.create.settings;

import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.security.SecurityUtils;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/** {@code GET/PUT /api/v1/settings/create}. */
@RestController
@RequestMapping("/api/v1/settings/create")
@PreAuthorize("isAuthenticated()")
public class CreatePreferencesController {

    private final CreatePreferencesService prefs;

    public CreatePreferencesController(CreatePreferencesService prefs) { this.prefs = prefs; }

    private static UUID me() {
        return SecurityUtils.getCurrentUserId().orElseThrow(() -> new UnauthorizedException("Sign in to continue.", "AUTH_REQUIRED"));
    }

    @GetMapping
    public CreatePreferencesService.Prefs get() { return prefs.get(me()); }

    @PutMapping
    public CreatePreferencesService.Prefs put(@RequestBody CreatePreferencesService.PrefsUpdate body) { return prefs.put(me(), body); }
}
