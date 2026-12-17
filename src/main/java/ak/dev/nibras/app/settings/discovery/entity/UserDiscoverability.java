package ak.dev.nibras.app.settings.discovery.entity;

import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import lombok.*;

import java.util.UUID;

/**
 * Search & discovery flags (spec §6). One row per user controlling how
 * discoverable they are. The reference design denormalises these into the
 * Elasticsearch document so an undiscoverable user costs zero extra queries;
 * this row is the source of truth and the {@code // SEAM} to that ES projection
 * (publish {@code profile.updated} → indexer patches {@code discover.*}).
 */
@Table("user_discoverability")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserDiscoverability {

    @Id
    @Column("user_id")
    private UUID userId;

    @Column("by_username")
    @Builder.Default
    private boolean byUsername = true;

    /**
     * "People who have my number in their contacts can find me." Defaults ON,
     * the same posture as WhatsApp/Telegram/Signal — a contact-sync feature that
     * is off by default finds nobody and looks broken. The toggle is enforced
     * inside the contact-match join, so switching it off genuinely removes the
     * account from phone matching.
     */
    @Column("by_phone")
    @Builder.Default
    private boolean byPhone = true;

    /** Same contract as {@link #byPhone}, for the email identity. */
    @Column("by_email")
    @Builder.Default
    private boolean byEmail = true;

    @Column("by_qr")
    @Builder.Default
    private boolean byQr = true;

    /** When false, the public profile emits {@code X-Robots-Tag: noindex} and is
     *  omitted from {@code sitemap.xml} (enforced in the Next.js route). */
    @Column("indexable")
    @Builder.Default
    private boolean indexable = true;

    public static UserDiscoverability defaultsFor(UUID userId) {
        return UserDiscoverability.builder().userId(userId).build();
    }
}
