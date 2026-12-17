package ak.dev.nibras.app.email;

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
 * The email send-ledger (notifications-email.md §4): one append-only row per
 * dispatch decision. Before this, a throttled or muted email left only a log
 * line — "why didn't I get the email?" was unanswerable, and the admin email
 * health strip had no data.
 */
@Table("email_send_log")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EmailSendLog {

    /** Dispatch decision — QUEUED means handed to the async sender. */
    public enum Outcome {QUEUED, THROTTLED, DISABLED, MUTED, NO_ADDRESS, SKIPPED, FAILED}

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("recipient_id")
    private UUID recipientId;

    @Column("kind")
    private String kind;

    @Column("group_key")
    private String groupKey;

    @jakarta.persistence.Enumerated(jakarta.persistence.EnumType.STRING)
    @Column("outcome")
    private Outcome outcome;

    @Column("error")
    private String error;

    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @BeforeInsert
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }
}
