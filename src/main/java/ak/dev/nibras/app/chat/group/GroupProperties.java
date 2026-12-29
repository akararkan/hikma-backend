package ak.dev.nibras.app.chat.group;

import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Every limit and window of the group-chat rules (spec §7), as configuration. Bound from {@code nibras.chat.groups.*}.
 * The defaults are the spec's; the owner can move any of them without a code change. Inconsistent values fail startup.
 */
@Component
@Getter
@Setter
@ConfigurationProperties(prefix = "nibras.chat.groups")
public class GroupProperties {

    /** Master switch for the v2 rules (permissions beyond the legacy set, bans, join requests, invitations…). OFF = legacy behaviour. */
    private boolean enabled = true;

    // ── size and text limits (§7.2) ──
    private int maxMembers = 256;
    private int nameMin = 1;
    private int nameMax = 64;
    private int descriptionMax = 500;

    // ── defaults by group size (§7.3) ──
    private boolean sizeBasedDefaults = true;
    private int smallGroupMax = 32;          // "under 33 members"
    private int largeGroupMin = 257;         // "over 256 members"
    /** What new members may read (§7.3). OFF is the spec default; the legacy behaviour was ALL. */
    private HistoryMode defaultHistoryMode = HistoryMode.OFF;

    // ── message rules (§7.5) ──
    /** Sender may edit for this long (0 = unlimited). */
    private int editWindowMinutes = 15;
    /** Sender may delete for everyone for this long (0 = unlimited). Admins are never bound by it. */
    private int deleteForEveryoneHours = 48;
    private int maxPins = 3;
    private int forwardMaxTargets = 5;
    /** A message forwarded this many times (in total) is marked "forwarded many times". */
    private int forwardedManyThreshold = 5;
    private int pollMinOptions = 2;
    private int pollMaxOptions = 12;
    /** @everyone: admins only, and at most this many per hour per group. */
    private int mentionEveryonePerHour = 3;
    /** Slow-mode choices, seconds (§7.3). */
    private List<Integer> slowModeSeconds = List.of(0, 10, 30, 60, 300);
    /** Disappearing-timer choices, seconds (§7.3): off, 24 h, 7 d, 90 d. */
    private List<Integer> disappearingSeconds = List.of(0, 86_400, 604_800, 7_776_000);
    /** Pin lifetimes, hours; 0 = until unpinned. */
    private List<Integer> pinExpiryHours = List.of(0, 24, 168, 720);
    /** Newcomer restriction ("cannot send links or media for the first N minutes") upper bound. */
    private int newMemberLimitMaxMinutes = 1_440;

    // ── joining (§7.4) ──
    private int invitationExpiryDays = 3;
    private int joinRequestPendingMax = 200;

    // ── receipts and counts (§7.5, §7.8) ──
    /** "Seen by" lists are shown up to this many members; above it only counts. */
    private int seenListMaxMembers = 50;

    // ── audit (§7.7) ──
    private int auditRetentionDays = 90;

    // ── scale (§7.8) ──
    /** Above this many readable members, bell notifications go through the queue worker in batches instead of inline. */
    private int asyncFanoutThreshold = 100;
    private int fanoutBatchSize = 500;
    /** Per-user group creation cap: a new account may create this many groups per day. */
    private int createPerDay = 10;

    @PostConstruct
    void validate() {
        require(maxMembers >= 2 && maxMembers <= 1_024, "nibras.chat.groups.max-members must be 2..1024");
        require(nameMin >= 1 && nameMax >= nameMin && nameMax <= 255, "name length limits are inconsistent");
        require(descriptionMax >= 0 && descriptionMax <= 2_000, "nibras.chat.groups.description-max out of range");
        require(smallGroupMax >= 2 && largeGroupMin > smallGroupMax, "small-group-max must be below large-group-min");
        require(editWindowMinutes >= 0 && deleteForEveryoneHours >= 0, "edit/delete windows must be >= 0");
        require(maxPins >= 1 && maxPins <= 20, "nibras.chat.groups.max-pins must be 1..20");
        require(pollMinOptions >= 2 && pollMaxOptions >= pollMinOptions && pollMaxOptions <= 20, "poll option limits are inconsistent");
        require(slowModeSeconds.contains(0), "slow-mode-seconds must include 0 (off)");
        require(disappearingSeconds.contains(0), "disappearing-seconds must include 0 (off)");
        require(invitationExpiryDays >= 1, "nibras.chat.groups.invitation-expiry-days must be >= 1");
        require(fanoutBatchSize >= 10, "nibras.chat.groups.fanout-batch-size must be >= 10");
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new IllegalStateException(message);
    }
}
