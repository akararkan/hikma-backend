package ak.dev.nibras.app.common.tag.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Editorial override on the trending-tags surface
 * (docs/admin/search-feed-trending.md §6.2): {@code BAN} drops a tag before
 * the top-K cut, {@code PIN} splices it at a rank after it. Consulted by
 * {@code TrendingTagJob} on every rebuild, so an override takes effect within
 * one refresh interval (≤10 min) with zero read-path changes.
 */
@Table("trending_tag_overrides")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TrendingTagOverride {

    public enum OverrideType {PIN, BAN}

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("tag_normalized")
    private String tagNormalized;

    /** ALL / QUESTION / RESEARCH / POST / REEL — ALL applies to every scope. */
    @Column("scope")
    private String scope;

    @Column("type")
    private OverrideType type;

    @Column("pinned_rank")
    private Integer pinnedRank;

    @Column("reason")
    private String reason;

    @Column("created_by")
    private UUID createdBy;

    @Column("expires_at")
    private LocalDateTime expiresAt;

    @Column("revoked_at")
    private LocalDateTime revokedAt;

    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @BeforeInsert
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }

    public boolean isActive() {
        return revokedAt == null
                && (expiresAt == null || expiresAt.isAfter(LocalDateTime.now()));
    }

    public boolean appliesTo(String targetScope) {
        return "ALL".equalsIgnoreCase(scope) || scope.equalsIgnoreCase(targetScope);
    }
}
