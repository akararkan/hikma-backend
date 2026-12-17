package ak.dev.nibras.app.admin.logs.views;

import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.PersistenceCreator;
import org.springframework.data.annotation.Transient;
import org.springframework.data.domain.Persistable;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A named Log-Explorer filter set, per admin (logs-audit.md §4.2).
 * Spring Data JDBC aggregate — a plain immutable object, no ORM session.
 */
@Table("admin_saved_log_views")
public class SavedLogView implements Persistable<UUID> {

    @Id
    private final UUID id;
    @Column("admin_id")
    private final UUID adminId;
    private final String name;
    /** The §4.1 grammar string, stored verbatim. */
    private final String query;
    @Column("created_at")
    private final LocalDateTime createdAt;

    /** True only for instances built by {@link #create}; rows read from the DB are never new. */
    @Transient
    private final boolean fresh;

    @PersistenceCreator
    SavedLogView(UUID id, UUID adminId, String name, String query, LocalDateTime createdAt) {
        this(id, adminId, name, query, createdAt, false);
    }

    private SavedLogView(UUID id, UUID adminId, String name, String query, LocalDateTime createdAt, boolean fresh) {
        this.id = id;
        this.adminId = adminId;
        this.name = name;
        this.query = query;
        this.createdAt = createdAt;
        this.fresh = fresh;
    }

    public static SavedLogView create(UUID adminId, String name, String query) {
        return new SavedLogView(UUID.randomUUID(), adminId, name.trim(), query.trim(), LocalDateTime.now(), true);
    }

    @Override public UUID getId()               { return id; }
    @Override public boolean isNew()            { return fresh; }
    public UUID getAdminId()                    { return adminId; }
    public String getName()                     { return name; }
    public String getQuery()                    { return query; }
    public LocalDateTime getCreatedAt()         { return createdAt; }
}
