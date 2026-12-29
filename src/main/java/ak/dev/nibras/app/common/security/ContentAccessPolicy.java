package ak.dev.nibras.app.common.security;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.messages.RbacMessages;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.enums.Role;

import java.util.UUID;

/**
 * THE content access policy — one place that decides who may do what to a publication
 * (docs/security/RBAC.md). Two roles exist, USER and ADMIN; the verbs are:
 *
 * <table>
 *   <caption>Verbs</caption>
 *   <tr><th>Verb</th><th>Who</th></tr>
 *   <tr><td>CREATE</td><td>any authenticated USER (sanctions and rate limits still apply elsewhere)</td></tr>
 *   <tr><td>EDIT</td><td><b>the author only</b> — nobody else, not even an ADMIN. Co-authors/contributors
 *       only where the OWNER added them (that is the owner delegating, decided by the model, not by role).</td></tr>
 *   <tr><td>DELETE</td><td>the author. An ADMIN may <em>take content down</em> (moderate) instead — with a
 *       mandatory reason, an audit record and a notice to the author — which is not an edit and not a
 *       silent delete.</td></tr>
 *   <tr><td>MODERATE</td><td>ADMIN: hold, take down, restore, decide appeals — through the moderation
 *       workflow / admin endpoints only.</td></tr>
 * </table>
 *
 * <p>Every service and controller that changes someone's words, media, layout, settings or ownership calls
 * {@link #requireEdit(UUID, UUID)} (or {@link #canEdit(UUID, UUID)}). A test scans the code base so a new
 * "ADMIN may edit" shortcut cannot sneak in (see {@code RbacPolicyScanTest}).</p>
 */
public final class ContentAccessPolicy {

    /** Minimum length of a takedown reason. */
    public static final int MIN_REASON_LENGTH = 5;

    private ContentAccessPolicy() {}

    // ── CREATE ────────────────────────────────────────────────────────────

    /** Any signed-in account may publish. */
    public static boolean canCreate(User actor) {
        return actor != null && actor.getId() != null;
    }

    // ── EDIT (author only) ────────────────────────────────────────────────

    public static boolean isOwner(UUID actorId, UUID ownerId) {
        return actorId != null && ownerId != null && actorId.equals(ownerId);
    }

    /** EDIT: the author, and only the author. */
    public static boolean canEdit(UUID actorId, UUID ownerId) {
        return isOwner(actorId, ownerId);
    }

    public static void requireEdit(UUID actorId, UUID ownerId) {
        if (!canEdit(actorId, ownerId)) {
            throw new ForbiddenException(RbacMessages.CONTENT_EDIT_FORBIDDEN_MSG, RbacMessages.CONTENT_EDIT_FORBIDDEN);
        }
    }

    // ── DELETE (author) ───────────────────────────────────────────────────

    public static boolean canDelete(UUID actorId, UUID ownerId) {
        return isOwner(actorId, ownerId);
    }

    public static void requireDelete(UUID actorId, UUID ownerId) {
        if (!canDelete(actorId, ownerId)) {
            throw new ForbiddenException(RbacMessages.CONTENT_DELETE_FORBIDDEN_MSG, RbacMessages.CONTENT_DELETE_FORBIDDEN);
        }
    }

    // ── RESTORE / PURGE (author; post actions) ────────────────────────────

    /** RESTORE a soft-deleted post of one's own: the author only, never an ADMIN (an admin REMOVES / restores through moderation). */
    public static boolean canRestore(UUID actorId, UUID ownerId) {
        return isOwner(actorId, ownerId);
    }

    public static void requireRestore(UUID actorId, UUID ownerId) {
        if (!canRestore(actorId, ownerId)) {
            throw new ForbiddenException(RbacMessages.CONTENT_RESTORE_FORBIDDEN_MSG, RbacMessages.CONTENT_RESTORE_FORBIDDEN);
        }
    }

    /** "Delete forever" now: the author only. */
    public static boolean canPurge(UUID actorId, UUID ownerId) {
        return isOwner(actorId, ownerId);
    }

    public static void requirePurge(UUID actorId, UUID ownerId) {
        if (!canPurge(actorId, ownerId)) {
            throw new ForbiddenException(RbacMessages.CONTENT_PURGE_FORBIDDEN_MSG, RbacMessages.CONTENT_PURGE_FORBIDDEN);
        }
    }

    /**
     * A post whose status is REMOVED (moderator takedown), PENDING_REVIEW (held) or REJECTED is in the moderators' hands:
     * its author may not edit, delete, restore or purge it (that would destroy the evidence). A null status is a legacy
     * published row.
     */
    public static boolean isLockedByModeration(String status) {
        if (status == null) return false;
        return switch (status.toUpperCase(java.util.Locale.ROOT)) {
            case "REMOVED", "PENDING_REVIEW", "REJECTED" -> true;
            default -> false;
        };
    }

    public static void requireNotLockedByModeration(String status) {
        if (isLockedByModeration(status)) {
            throw new ForbiddenException(RbacMessages.POST_LOCKED_BY_MODERATION_MSG, RbacMessages.POST_LOCKED_BY_MODERATION);
        }
    }

    // ── MODERATE (ADMIN) ──────────────────────────────────────────────────

    public static boolean isAdmin(User actor) {
        return actor != null && actor.getRole() == Role.ADMIN;
    }

    /** HIDE / HOLD / TAKEDOWN / RESTORE / decide appeals. */
    public static boolean canModerate(User actor) {
        return isAdmin(actor);
    }

    public static void requireModerator(User actor) {
        if (!canModerate(actor)) {
            throw new ForbiddenException(RbacMessages.MODERATION_ADMIN_ONLY_MSG, RbacMessages.MODERATION_ADMIN_ONLY);
        }
    }

    /** A takedown without a reason is refused: moderation is accountable. Returns the trimmed reason. */
    public static String requireTakedownReason(String reason) {
        String r = reason == null ? "" : reason.trim();
        if (r.length() < MIN_REASON_LENGTH) {
            throw new BadRequestException(RbacMessages.TAKEDOWN_REASON_REQUIRED_MSG, RbacMessages.TAKEDOWN_REASON_REQUIRED);
        }
        return r;
    }

    // ── client-facing capabilities ────────────────────────────────────────

    /** What a viewer may do with one piece of content — sent additively on content DTOs. */
    public record Capabilities(boolean canEdit, boolean canDelete, boolean canModerate) {
        public static final Capabilities NONE = new Capabilities(false, false, false);
    }

    /** Capabilities of {@code viewer} for content authored by {@code ownerId}. */
    public static Capabilities capabilities(User viewer, UUID ownerId) {
        if (viewer == null) return Capabilities.NONE;
        return new Capabilities(canEdit(viewer.getId(), ownerId), canDelete(viewer.getId(), ownerId), canModerate(viewer));
    }

    public static Capabilities capabilities(UUID viewerId, boolean viewerIsAdmin, UUID ownerId) {
        if (viewerId == null) return Capabilities.NONE;
        return new Capabilities(canEdit(viewerId, ownerId), canDelete(viewerId, ownerId), viewerIsAdmin);
    }
}
