package ak.dev.nibras.app.media.entity;

import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.user.enums.Role;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Per-role daily upload quota (admin media-storage.md §8). Roles WITHOUT a
 * row (or with {@code enabled=false}) are unenforced — that is how ADMIN and
 * the staff tiers stay unlimited. Counted against upload intents since
 * midnight UTC, using declared original sizes.
 */
@Table("media_quotas")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MediaQuota {

    @Id
    @Column("role")
    private Role role;

    @Column("daily_uploads")
    private int dailyUploads;

    @Column("daily_bytes")
    private long dailyBytes;

    @Column("enabled")
    @Builder.Default
    private boolean enabled = true;
}
