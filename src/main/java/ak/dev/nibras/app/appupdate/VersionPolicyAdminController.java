package ak.dev.nibras.app.appupdate;

import ak.dev.nibras.app.security.SecurityUtils;
import ak.dev.nibras.app.user.entity.User;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The release manager's tool (docs/update/BRIEF.md 6.3). The chain already requires ADMIN on {@code /api/v1/admin/**}; on top of that only the named
 * release admins ({@link ReleaseAdmins}) may use these two routes. Never gated by the 426 filter: "stop everything" must stay reachable.
 */
@RestController
@RequestMapping("/api/v1/admin/app/version-policy")
@PreAuthorize("hasRole('ADMIN') and @appReleaseAdmins.allowed(authentication)")
public class VersionPolicyAdminController {

    private static final int DEFAULT_LIMIT = 50, MAX_LIMIT = 200;

    private final VersionPolicyService service;

    public VersionPolicyAdminController(VersionPolicyService service) {
        this.service = service;
    }

    /** Replaces the policy of a platform. 400 {@code {"code": ...}} when {@code parsePolicy} refuses it. */
    @PutMapping("/{platform}")
    public ResponseEntity<String> put(@PathVariable String platform, @RequestBody Object body) {
        if (!VersionPolicyService.isPlatform(platform)) return bad("platform");
        String by = SecurityUtils.getCurrentUser().map(User::getUsername).orElse("unknown");
        try {
            return json(service.save(platform, body, by));
        } catch (InvalidPolicyException e) {
            return bad(e.code());
        }
    }

    /** Who changed what and when (newest first), {@code before} and {@code after} in the shape of the public policy. */
    @GetMapping("/{platform}/audit")
    public ResponseEntity<String> audit(@PathVariable String platform, @RequestParam(value = "limit", defaultValue = "50") int limit) {
        if (!VersionPolicyService.isPlatform(platform)) return bad("platform");
        int n = limit < 1 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        return json(service.auditJson(platform, n));
    }

    private static ResponseEntity<String> json(String body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    private static ResponseEntity<String> bad(String code) {
        String body = "{\"code\":\"" + code + "\",\"errorCode\":\"APP_VERSION_POLICY_INVALID\",\"message\":\"The policy is not valid: " + code + "\"}";
        return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON).body(body);
    }
}
