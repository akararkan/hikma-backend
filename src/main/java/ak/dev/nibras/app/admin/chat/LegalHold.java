package ak.dev.nibras.app.admin.chat;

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
 * A chat legal hold (chat-oversight.md §8): the ONLY sanctioned path to
 * message content, dual-controlled — the admin who opens a hold can never be
 * the one who approves it, and content is released only on execute, bounded
 * to the newest 500 messages of one conversation. Every transition audits as
 * {@code LEGAL_HOLD_*}; the row itself is the case file.
 */
@Table("legal_holds")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LegalHold {

    public enum Status {OPEN, APPROVED, EXECUTED, REJECTED}

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("conversation_id")
    private UUID conversationId;

    /** Case reference — ticket / court order / DSA request id. Required. */
    @Column("reason")
    private String reason;

    @Column("status")
    @Builder.Default
    private Status status = Status.OPEN;

    @Column("opened_by")
    private UUID openedBy;

    @Column("opened_at")
    @InsertOnlyProperty
    private LocalDateTime openedAt;

    @Column("approved_by")
    private UUID approvedBy;

    @Column("approved_at")
    private LocalDateTime approvedAt;

    @Column("executed_by")
    private UUID executedBy;

    @Column("executed_at")
    private LocalDateTime executedAt;

    /** How many messages the execute read returned. */
    @Column("message_count")
    private Integer messageCount;

    @Column("decision_note")
    private String decisionNote;

    @BeforeInsert
    void onCreate() {
        if (openedAt == null) openedAt = LocalDateTime.now();
    }
}
