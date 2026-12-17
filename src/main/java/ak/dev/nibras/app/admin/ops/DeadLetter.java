package ak.dev.nibras.app.admin.ops;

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
 * The DLQ parking lot (operations.md §5.2): before this, the dead-letter
 * drain ACK'd and discarded every poison message after one ERROR log line —
 * the payload was unrecoverable. Now each dead letter parks here for browse /
 * requeue / discard.
 */
@Table("dead_letters")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DeadLetter {

    public enum Status {PARKED, REQUEUED, DISCARDED}

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("original_exchange")
    private String originalExchange;

    @Column("original_queue")
    private String originalQueue;

    @Column("routing_key")
    private String routingKey;

    /** Jackson {@code __TypeId__} header — the event class. */
    @Column("type_id")
    private String typeId;

    /** Raw payload, base64-encoded (JSON bodies stay readable after decode). */
    @Column("payload_b64")
    private String payloadB64;

    @Column("headers_json")
    private String headersJson;

    @Column("status")
    @Builder.Default
    private Status status = Status.PARKED;

    @Column("received_at")
    @InsertOnlyProperty
    private LocalDateTime receivedAt;

    @Column("resolved_at")
    private LocalDateTime resolvedAt;

    @Column("resolved_by")
    private UUID resolvedBy;

    @BeforeInsert
    void onCreate() {
        if (receivedAt == null) receivedAt = LocalDateTime.now();
    }
}
