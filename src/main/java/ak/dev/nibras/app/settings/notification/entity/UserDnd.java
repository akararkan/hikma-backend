package ak.dev.nibras.app.settings.notification.entity;

import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import lombok.*;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.UUID;

/**
 * Do-Not-Disturb window (spec §8). Evaluated in the <em>user's own IANA
 * timezone</em> (stored on {@code User.timezone}), never a UTC offset — offsets
 * break on DST. Windows that cross midnight (22:00 → 07:00) are handled
 * explicitly by {@code DndEvaluator}.
 */
@Table("user_dnd")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserDnd {

    @Id
    @Column("user_id")
    private UUID userId;

    /**
     * IANA timezone the window is evaluated in (e.g. {@code Asia/Baghdad}). A
     * zone id, never a UTC offset — offsets break on DST changes. Defaults to
     * UTC; mirrors {@code User.timezone} but is kept here so DND evaluation is
     * self-contained.
     */
    @Column("timezone")
    @Builder.Default
    private String timezone = "UTC";

    /** Master switch — off means DND never applies (window fields ignored). */
    @Column("enabled")
    @Builder.Default
    private boolean enabled = false;

    /** Local start of the quiet window. */
    @Column("start_time")
    private LocalTime startTime;

    /** Local end of the quiet window. */
    @Column("end_time")
    private LocalTime endTime;

    /**
     * Bitmask of active days (bit {@code 1 << (DayOfWeek.getValue()-1)};
     * Monday = bit 0). {@code 0} means "every day".
     */
    @Column("days_mask")
    @Builder.Default
    private int daysMask = 0;

    /** Ad-hoc "mute until" that overrides the window (snooze). */
    @Column("mute_until")
    private LocalDateTime muteUntil;
}
