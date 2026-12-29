package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.user.entity.User;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** Staff = the signed-in person of this request has the ADMIN authority and is the author of the text. */
@Component
public class SecurityStaffCheck implements StaffCheck {

    @Override
    public boolean isStaff(UUID userId) {
        if (userId == null) return false;
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || !a.isAuthenticated() || a.getAuthorities().stream().noneMatch(g -> "ROLE_ADMIN".equals(g.getAuthority()))) return false;
        return a.getPrincipal() instanceof User u && userId.equals(u.getId());
    }
}
