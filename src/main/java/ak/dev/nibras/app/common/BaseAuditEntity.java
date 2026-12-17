package ak.dev.nibras.app.common;

import ak.dev.nibras.app.common.enums.AuditAction;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import ak.dev.nibras.app.common.jdbc.BeforeUpdate;
import ak.dev.nibras.app.security.SecurityUtils;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import org.springframework.data.annotation.CreatedBy;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedBy;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.LocalDateTime;
import java.util.UUID;

@Getter
@Setter
@MappedSuperclass
@EntityListeners(AuditingEntityListener.class)
public abstract class BaseAuditEntity {

    // ── When ──────────────────────────────────────────────────────────────────

    @CreatedDate
    @Column(name = "created_at", updatable = false, nullable = false)
    @org.springframework.data.relational.core.mapping.Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @LastModifiedDate
    @Column(name = "updated_at", nullable = false)
    @org.springframework.data.relational.core.mapping.Column("updated_at")
    private LocalDateTime updatedAt;

    // ── Who ───────────────────────────────────────────────────────────────────

    @CreatedBy
    @Column(name = "created_by", updatable = false)
    @org.springframework.data.relational.core.mapping.Column("created_by")
    @InsertOnlyProperty
    private UUID createdBy;

    @LastModifiedBy
    @Column(name = "updated_by")
    @org.springframework.data.relational.core.mapping.Column("updated_by")
    private UUID updatedBy;

    // ── Where (IP + Device) ───────────────────────────────────────────────────

    @Column(name = "created_by_ip", updatable = false, length = 45)
    @org.springframework.data.relational.core.mapping.Column("created_by_ip")
    @InsertOnlyProperty
    private String createdByIp;

    @Column(name = "updated_by_ip", length = 45)
    @org.springframework.data.relational.core.mapping.Column("updated_by_ip")
    private String updatedByIp;

    @Column(name = "created_by_device", updatable = false, length = 300)
    @org.springframework.data.relational.core.mapping.Column("created_by_device")
    @InsertOnlyProperty
    private String createdByDevice;

    @Column(name = "updated_by_device", length = 300)
    @org.springframework.data.relational.core.mapping.Column("updated_by_device")
    private String updatedByDevice;

    // ── What ──────────────────────────────────────────────────────────────────

    @Enumerated(EnumType.STRING)
    @Column(name = "last_action", length = 30)
    @org.springframework.data.relational.core.mapping.Column("last_action")
    private AuditAction lastAction;

    @Column(name = "action_note", length = 500)
    @org.springframework.data.relational.core.mapping.Column("action_note")
    private String actionNote;

    // ── Lifecycle hooks ───────────────────────────────────────────────────────

    @PrePersist
    @BeforeInsert
    protected void onPrePersist() {
        stamp(true);
        captureRequestContext(true);
        if (lastAction == null) lastAction = AuditAction.CREATE;
    }

    @PreUpdate
    @BeforeUpdate
    protected void onPreUpdate() {
        stamp(false);
        captureRequestContext(false);
        if (lastAction == null) lastAction = AuditAction.UPDATE;
    }

    /**
     * When / who. Same rules Spring Data auditing applies: creation stamps both
     * pairs, a modification only the "updated" pair, and the acting user is
     * recorded only when there is one (jobs and consumers have none).
     */
    private void stamp(boolean isCreate) {
        LocalDateTime now = LocalDateTime.now();
        UUID actor = SecurityUtils.getCurrentUserId().orElse(null);
        if (isCreate) {
            if (createdAt == null) createdAt = now;
            if (createdBy == null) createdBy = actor;
        }
        updatedAt = now;
        if (actor != null) updatedBy = actor;
    }

    private void captureRequestContext(boolean isCreate) {
        try {
            var reqAttrs = RequestContextHolder.getRequestAttributes();
            if (reqAttrs instanceof ServletRequestAttributes servletReqAttrs) {
                var request = servletReqAttrs.getRequest();
                String ip     = extractIp(request);
                String device = request.getHeader("User-Agent");
                String safeDevice = device != null
                        ? device.substring(0, Math.min(device.length(), 300)) : null;

                if (isCreate) {
                    this.createdByIp     = ip;
                    this.createdByDevice = safeDevice;
                } else {
                    this.updatedByIp     = ip;
                    this.updatedByDevice = safeDevice;
                }
            }
        } catch (Exception ignored) {
            // Non-HTTP contexts (batch jobs, tests) — silently skip
        }
    }

    private String extractIp(jakarta.servlet.http.HttpServletRequest request) {
        String ip = request.getHeader("X-Forwarded-For");
        if (ip != null && !ip.isBlank()) return ip.split(",")[0].trim();
        ip = request.getHeader("X-Real-IP");
        if (ip != null && !ip.isBlank()) return ip.trim();
        return request.getRemoteAddr();
    }

    // ── Helper: set action context ─────────────────────────────────────────────

    public void audit(AuditAction action, String note) {
        this.lastAction  = action;
        this.actionNote  = note;
    }

    public void audit(AuditAction action) {
        this.lastAction = action;
    }
}
