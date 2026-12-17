package ak.dev.nibras.app.user.entity;

import ak.dev.nibras.app.common.jdbc.BeforeUpdate;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.annotation.Transient;
import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.common.AuditedAggregate;
import ak.dev.nibras.app.user.enums.NotificationType;
import lombok.*;

import java.time.LocalDateTime;
import java.util.UUID;

@Table("notifications")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class Notification extends AuditedAggregate {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    /** Who receives this notification */
    @Column("user_id")
    @Getter(AccessLevel.NONE)
    private UUID userId;

    /** Not a column — loaded with the row by {@code NotificationHydrator}. */
    @Transient
    private User user;

    public UUID getUserId() {
        return user != null ? user.getId() : userId;
    }

    /** Who triggered this notification — null for system notifications */
    @Column("actor_id")
    @Getter(AccessLevel.NONE)
    private UUID actorId;

    /** Not a column — loaded with the row by {@code NotificationHydrator}. */
    @Transient
    private User actor;

    public UUID getActorId() {
        return actor != null ? actor.getId() : actorId;
    }

    @Column("type")
    private NotificationType type;

    @Column("title")
    private String title;

    @Column("body")
    private String body;

    /** Optional reference to the related resource (publication, comment, etc.) */
    @Column("resource_id")
    private UUID resourceId;

    @Column("resource_type")
    private String resourceType;

    @Column("is_read")
    @Builder.Default
    private boolean isRead = false;

    @Column("read_at")
    private LocalDateTime readAt;

    // ── Aggregation ────────────────────────────────────────────────────
    /**
     * Coalescing key — same {@code (userId, groupKey)} unread rows are merged
     * into one. Format is {@code TYPE:resourceId} (e.g. {@code POST_REACTED:abc}).
     * Null disables aggregation for one-off notifications (system / unblock /
     * accepted / etc.).
     */
    @Column("group_key")
    private String groupKey;

    /** Number of underlying events this row represents. Defaults to 1. */
    @Column("aggregate_count")
    @Builder.Default
    private Long aggregateCount = 1L;

    /** Most recent actor in the aggregated stream — surfaced as the avatar. */
    @Column("last_actor_id")
    @Getter(AccessLevel.NONE)
    private UUID lastActorId;

    /** Not a column — loaded with the row by {@code NotificationHydrator}. */
    @Transient
    private User lastActor;

    public UUID getLastActorId() {
        return lastActor != null ? lastActor.getId() : lastActorId;
    }

    public void markAsRead() {
        this.isRead  = true;
        this.readAt  = LocalDateTime.now();
    }

    /**
     * Coalesce another event into this notification: bump the count, update
     * {@link #lastActor}, refresh {@code createdAt} so the row floats to the
     * top of the inbox.
     */
    public void coalesce(User newActor, String newBody) {
        this.aggregateCount = (this.aggregateCount == null ? 1L : this.aggregateCount) + 1L;
        if (newActor != null) {
            this.lastActor = newActor;
            // The latest actor becomes the primary avatar so the inbox row
            // shows whoever triggered the most recent event.
            this.actor = newActor;
        }
        if (newBody != null) {
            this.body = newBody;
        }
        // Bump createdAt so the inbox sort order brings the coalesced row up.
        // Updates BaseAuditEntity#updatedAt automatically; we touch createdAt
        // directly because the inbox is ordered by it.
        this.setCreatedAt(LocalDateTime.now());
        // A new event resets the read state — user should re-see it.
        this.isRead = false;
        this.readAt = null;
    }

    @BeforeInsert
    @BeforeUpdate
    void syncForeignKeys() {
        if (user != null) userId = user.getId();
        if (actor != null) actorId = actor.getId();
        if (lastActor != null) lastActorId = lastActor.getId();
    }
}
