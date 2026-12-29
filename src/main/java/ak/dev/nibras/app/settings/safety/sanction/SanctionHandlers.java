package ak.dev.nibras.app.settings.safety.sanction;

import ak.dev.nibras.app.admin.moderation.ModerationRecorder;
import ak.dev.nibras.app.admin.support.AdminAuditor;
import ak.dev.nibras.app.audit.enums.AuditOperation;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ConflictException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.common.pagination.CursorSlice;
import ak.dev.nibras.app.common.pagination.Keyset;
import ak.dev.nibras.app.cqrs.CommandHandler;
import ak.dev.nibras.app.cqrs.QueryHandler;
import ak.dev.nibras.app.settings.safety.sanction.SanctionContracts.*;
import ak.dev.nibras.app.settings.safety.sanction.SanctionPolicy.Restrictions;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.enums.Role;
import ak.dev.nibras.app.user.repository.RefreshTokenRepository;
import ak.dev.nibras.app.user.repository.UserRepository;
import ak.dev.nibras.app.user.service.NotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Issuing, lifting and reading sanctions ({@link SanctionContracts}). */
public final class SanctionHandlers {

    private SanctionHandlers() { }

    private static final String STAFF = "hasRole('ADMIN')";
    /** Staff accounts are managed by role changes, not sanctions. */
    private static final Set<Role> NOT_SANCTIONABLE = Set.of(Role.ADMIN);

    /** Recomputes a member's restrictions from their sanctions and applies the consequences. */
    @Slf4j
    @Component
    @RequiredArgsConstructor
    public static class Enforcement {

    /** Guest mode: tells the CDN and the guest projection that this changed (fire-and-forget, never throws). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.guest.events.GuestVisibilityChangedPublisher guestPurge;


        private final UserSanctionRepository sanctions;
        private final RefreshTokenRepository refreshTokens;
        private final NotificationService notifications;
        private final ModerationRecorder moderation;
        private final AdminAuditor auditor;

        public Restrictions apply(UUID userId) {
            Restrictions r = SanctionPolicy.restrictionsOf(sanctions.findByUser(userId), LocalDateTime.now());
            sanctions.writeRestrictions(userId, r.suspendedUntil(), r.postingRestrictedUntil());
            ak.dev.nibras.app.guest.events.GuestPurge.user(guestPurge, userId);
            return r;
        }

        void signOutEverywhere(UUID userId) {
            refreshTokens.revokeAllForUser(userId);
        }

        void record(UserSanction s, String action, String reason) {
            moderation.decision("USER", s.getUserId().toString(), action, reason, s.getReportId(),
                    "sanction=" + s.getId() + " type=" + s.getType() + " endsAt=" + s.getEndsAt());
            auditor.record(AuditOperation.UPDATE, "User", s.getUserId(), action, reason);
        }

        void tell(UUID userId, String title, String body) {
            try {
                notifications.sendSystemNotification(userId, title, body);
            } catch (Exception e) {
                log.debug("[SANCTIONS] notification to {} skipped: {}", userId, e.getMessage());
            }
        }
    }

    @Component
    @RequiredArgsConstructor
    public static class IssueHandler implements CommandHandler<IssueSanctionCommand, SanctionDto> {

        private final UserRepository users;
        private final UserSanctionRepository sanctions;
        private final Enforcement enforcement;

        @Override
        @PreAuthorize(STAFF)
        public SanctionDto handle(IssueSanctionCommand c) {
            if (c.userId().equals(c.staffId())) {
                throw new BadRequestException("You cannot sanction your own account.", "SELF_SANCTION");
            }
            User target = users.findById(c.userId()).filter(u -> u.getDeletedAt() == null)
                    .orElseThrow(() -> new ResourceNotFoundException("User", "id", c.userId()));
            if (NOT_SANCTIONABLE.contains(target.getRole())) {
                throw new ForbiddenException("Staff accounts are managed by changing their role, not by sanctions.",
                        "STAFF_NOT_SANCTIONABLE");
            }
            User staff = users.findById(c.staffId()).orElseThrow();
            if (c.type() == SanctionType.BAN && staff.getRole() != Role.ADMIN) {
                throw new ForbiddenException("Only an admin can ban an account.", "BAN_REQUIRES_ADMIN");
            }
            if (c.type().needsDuration() && c.durationHours() == null) {
                throw new BadRequestException("Give the duration in hours (1 to 8760).", "DURATION_REQUIRED");
            }
            if (!c.type().needsDuration() && c.durationHours() != null) {
                throw new BadRequestException("A " + c.type() + " has no duration.", "DURATION_NOT_ALLOWED");
            }

            LocalDateTime now = LocalDateTime.now();
            UserSanction saved = sanctions.insert(UserSanction.builder()
                    .userId(target.getId())
                    .type(c.type())
                    .reason(c.reason().trim())
                    .reportId(c.reportId())
                    .issuedBy(c.staffId())
                    .startsAt(now)
                    .endsAt(c.type().needsDuration() ? now.plusHours(c.durationHours()) : null)
                    .build());

            Restrictions r = enforcement.apply(target.getId());
            if (c.type().removesAccess()) enforcement.signOutEverywhere(target.getId());
            enforcement.record(saved, "SANCTION_" + c.type(), saved.getReason());
            enforcement.tell(target.getId(), title(c.type()), body(c.type(), saved.getReason(), r));
            return SanctionDto.of(saved, now);
        }

        private static String title(SanctionType type) {
            return switch (type) {
                case WARNING -> "You received a warning";
                case POSTING_RESTRICTION -> "Your account can't publish for now";
                case SUSPENSION -> "Your account is suspended";
                case BAN -> "Your account is banned";
            };
        }

        private static String body(SanctionType type, String reason, Restrictions r) {
            String why = " Reason: " + reason;
            return switch (type) {
                case WARNING -> "Staff reviewed your activity." + why
                        + " Repeated problems can lead to restrictions.";
                case POSTING_RESTRICTION -> "You can still read and react, but you cannot publish or send anything "
                        + SanctionPolicy.describeUntil(r.postingRestrictedUntil()) + "." + why;
                case SUSPENSION, BAN -> "Your account is suspended "
                        + SanctionPolicy.describeUntil(r.suspendedUntil()) + "." + why;
            };
        }
    }

    @Component
    @RequiredArgsConstructor
    public static class LiftHandler implements CommandHandler<LiftSanctionCommand, SanctionDto> {

        private final UserSanctionRepository sanctions;
        private final Enforcement enforcement;

        @Override
        @PreAuthorize(STAFF)
        public SanctionDto handle(LiftSanctionCommand c) {
            UserSanction s = sanctions.findById(c.id())
                    .orElseThrow(() -> new ResourceNotFoundException("Sanction", "id", c.id()));
            LocalDateTime now = LocalDateTime.now();
            if (s.getLiftedAt() != null) {
                throw new ConflictException("This sanction was already lifted.", "SANCTION_ALREADY_LIFTED");
            }
            if (s.getType() != SanctionType.WARNING && !s.inForce(now)) {
                throw new ConflictException("This sanction has already ended.", "SANCTION_ENDED");
            }
            s.setLiftedAt(now);
            s.setLiftedBy(c.staffId());
            s.setLiftReason(c.reason().trim());
            UserSanction saved = sanctions.update(s);
            Restrictions r = enforcement.apply(s.getUserId());
            enforcement.record(saved, "SANCTION_LIFTED", c.reason().trim());
            if (s.getType() != SanctionType.WARNING) {
                enforcement.tell(s.getUserId(), "A restriction on your account was lifted",
                        r.suspendedUntil() == null && r.postingRestrictedUntil() == null
                                ? "Your account has no restrictions any more."
                                : "Other restrictions are still in force; see Settings → Safety.");
            }
            return SanctionDto.of(saved, now);
        }
    }

    @Component
    @RequiredArgsConstructor
    public static class UserStatusHandler implements QueryHandler<UserSanctionsQuery, SanctionStatusDto> {

        private final UserSanctionRepository sanctions;

        @Override
        @PreAuthorize("hasRole('ADMIN')")
        public SanctionStatusDto handle(UserSanctionsQuery q) {
            return status(q.userId(), sanctions.findByUser(q.userId()));
        }
    }

    @Component
    @RequiredArgsConstructor
    public static class MyStatusHandler implements QueryHandler<MySanctionsQuery, SanctionStatusDto> {

        private final UserSanctionRepository sanctions;

        @Override
        public SanctionStatusDto handle(MySanctionsQuery q) {
            return status(q.userId(), sanctions.findByUser(q.userId()));
        }
    }

    @Component
    @RequiredArgsConstructor
    public static class InForceHandler implements QueryHandler<SanctionsInForceQuery, CursorSlice<SanctionDto>> {

        private final UserSanctionRepository sanctions;

        @Override
        @PreAuthorize("hasRole('ADMIN')")
        public CursorSlice<SanctionDto> handle(SanctionsInForceQuery q) {
            Keyset after = Keyset.decode(q.cursor());
            int size = Keyset.clamp(q.limit());
            LocalDateTime now = LocalDateTime.now();
            List<UserSanction> rows = sanctions.findInForce(now,
                    after == null ? null : after.time(), after == null ? null : after.id(), size + 1);
            return CursorSlice.of(rows, size, s -> new Keyset(s.getCreatedAt(), s.getId()),
                    page -> page.stream().map(s -> SanctionDto.of(s, now)).toList());
        }
    }

    static SanctionStatusDto status(UUID userId, List<UserSanction> history) {
        LocalDateTime now = LocalDateTime.now();
        Restrictions r = SanctionPolicy.restrictionsOf(history, now);
        return new SanctionStatusDto(userId,
                r.suspendedUntil() != null, r.suspendedUntil(),
                r.postingRestrictedUntil() != null || r.suspendedUntil() != null, r.postingRestrictedUntil(),
                history.stream().map(s -> SanctionDto.of(s, now)).toList());
    }
}
