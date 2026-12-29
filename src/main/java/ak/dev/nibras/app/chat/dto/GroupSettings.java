package ak.dev.nibras.app.chat.dto;

import ak.dev.nibras.app.chat.enums.MemberScope;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Group configuration, persisted as a single {@code jsonb} column on the
 * conversation so new knobs can be added without a migration.
 *
 * <p>Mutable Lombok bean (not a record) because Jackson round-trips it by
 * field (it is stored as jsonb), and partial {@code PATCH} updates set
 * individual knobs.</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class GroupSettings {

    /** ALL_MEMBERS = everyone can post; ADMINS_ONLY = broadcast-style. */
    @Builder.Default
    private MemberScope sendMode = MemberScope.ALL_MEMBERS;

    @Builder.Default
    private MemberScope whoCanAddMembers = MemberScope.ALL_MEMBERS;

    @Builder.Default
    private MemberScope whoCanEditInfo = MemberScope.ADMINS_ONLY;

    @Builder.Default
    private MemberScope whoCanPin = MemberScope.ADMINS_ONLY;

    /** When true, admins (not only the owner) may promote members to admin. */
    @Builder.Default
    private boolean adminsCanPromote = false;

    /** When true, new joiners see messages sent before they joined. */
    @Builder.Default
    private boolean historyVisibleToNewMembers = true;

    /** Telegram slow mode — non-admin members may send at most one message per
     *  this many seconds (0 = off). */
    @Builder.Default
    private int slowModeSeconds = 0;

    // ── v2 knobs (docs/chat/CHAT_GROUPS.md). All NULLABLE on purpose: null = "not set", which resolves to the
    //    effective default below and — in a PATCH — means "leave unchanged". Old clients that never send these keep
    //    working and can never reset them by accident. ───────────────────────────────────────────────────────────
    private MemberScope whoCanSendMedia;       // photos, video, voice, files, locations
    private MemberScope whoCanSendLinks;
    private MemberScope whoCanCreatePolls;
    private MemberScope whoCanShareInvite;     // ALL_MEMBERS lets members mint an additional invite link
    /** Join via link needs an admin's approval. */
    private Boolean requireJoinApproval;
    /** Newcomers cannot send links or media for their first N minutes (0/null = off). */
    private Integer newMemberRestrictMinutes;
    /** What new members may read. Null = legacy {@link #historyVisibleToNewMembers}. */
    private ak.dev.nibras.app.chat.group.HistoryMode historyMode;

    public MemberScope effSendMedia()   { return whoCanSendMedia   == null ? MemberScope.ALL_MEMBERS : whoCanSendMedia; }
    public MemberScope effSendLinks()   { return whoCanSendLinks   == null ? MemberScope.ALL_MEMBERS : whoCanSendLinks; }
    public MemberScope effCreatePolls() { return whoCanCreatePolls == null ? MemberScope.ALL_MEMBERS : whoCanCreatePolls; }
    public MemberScope effShareInvite() { return whoCanShareInvite == null ? MemberScope.ADMINS_ONLY : whoCanShareInvite; }
    public boolean effRequireJoinApproval() { return Boolean.TRUE.equals(requireJoinApproval); }
    public int effNewMemberRestrictMinutes() { return newMemberRestrictMinutes == null ? 0 : Math.max(0, newMemberRestrictMinutes); }
    public ak.dev.nibras.app.chat.group.HistoryMode effHistoryMode() {
        if (historyMode != null) return historyMode;
        return historyVisibleToNewMembers ? ak.dev.nibras.app.chat.group.HistoryMode.ALL
                                          : ak.dev.nibras.app.chat.group.HistoryMode.OFF;
    }
    /** Announcement mode (§7.3): only admins can send; members can still react. Stored as {@code sendMode = ADMINS_ONLY}. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isAnnouncementMode() { return sendMode == MemberScope.ADMINS_ONLY; }

    /**
     * A PATCH: the legacy primitive knobs are replaced as before (clients always sent them all); the v2 knobs only
     * change when the incoming value is non-null.
     */
    public GroupSettings mergedWith(GroupSettings in) {
        if (in == null) return this;
        GroupSettings m = GroupSettings.builder()
                .sendMode(in.sendMode).whoCanAddMembers(in.whoCanAddMembers).whoCanEditInfo(in.whoCanEditInfo)
                .whoCanPin(in.whoCanPin).adminsCanPromote(in.adminsCanPromote)
                .historyVisibleToNewMembers(in.historyVisibleToNewMembers).slowModeSeconds(in.slowModeSeconds)
                .build();
        m.whoCanSendMedia   = in.whoCanSendMedia   != null ? in.whoCanSendMedia   : whoCanSendMedia;
        m.whoCanSendLinks   = in.whoCanSendLinks   != null ? in.whoCanSendLinks   : whoCanSendLinks;
        m.whoCanCreatePolls = in.whoCanCreatePolls != null ? in.whoCanCreatePolls : whoCanCreatePolls;
        m.whoCanShareInvite = in.whoCanShareInvite != null ? in.whoCanShareInvite : whoCanShareInvite;
        m.requireJoinApproval = in.requireJoinApproval != null ? in.requireJoinApproval : requireJoinApproval;
        m.newMemberRestrictMinutes = in.newMemberRestrictMinutes != null ? in.newMemberRestrictMinutes : newMemberRestrictMinutes;
        m.historyMode = in.historyMode != null ? in.historyMode : historyMode;
        return m;
    }

    /** Sensible defaults for a freshly created group. */
    public static GroupSettings defaults() {
        return GroupSettings.builder().build();
    }

    /**
     * Defaults by group size (spec §7.3 table). Small groups (≤ 32) let everyone edit the info and add people; large
     * groups (≥ 257) restrict both to admins. Everything else follows the table's "All members / Only admins".
     */
    public static GroupSettings defaultsFor(int memberCount, int smallMax, int largeMin,
                                            ak.dev.nibras.app.chat.group.HistoryMode history) {
        GroupSettings s = GroupSettings.builder().build();
        boolean small = memberCount <= smallMax;
        boolean large = memberCount >= largeMin;
        s.whoCanEditInfo = small ? MemberScope.ALL_MEMBERS : MemberScope.ADMINS_ONLY;
        s.whoCanAddMembers = large ? MemberScope.ADMINS_ONLY : (small ? MemberScope.ALL_MEMBERS : MemberScope.ALL_MEMBERS);
        s.whoCanShareInvite = MemberScope.ADMINS_ONLY;
        s.historyMode = history;
        s.historyVisibleToNewMembers = history == ak.dev.nibras.app.chat.group.HistoryMode.ALL;
        return s;
    }
}
