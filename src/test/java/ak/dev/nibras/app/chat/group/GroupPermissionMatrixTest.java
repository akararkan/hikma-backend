package ak.dev.nibras.app.chat.group;

import ak.dev.nibras.app.chat.dto.GroupSettings;
import ak.dev.nibras.app.chat.enums.GroupAction;
import ak.dev.nibras.app.chat.enums.MemberRole;
import ak.dev.nibras.app.chat.enums.MemberScope;
import ak.dev.nibras.app.chat.permission.GroupPermissions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.EnumMap;
import java.util.Map;
import java.util.stream.Stream;

import static ak.dev.nibras.app.chat.enums.GroupAction.*;
import static ak.dev.nibras.app.chat.enums.MemberRole.*;
import static org.assertj.core.api.Assertions.assertThat;

/** The permission matrix: every role × every action, for the default settings AND with each knob flipped. */
class GroupPermissionMatrixTest {

    static final MemberScope ALL = MemberScope.ALL_MEMBERS, ADM = MemberScope.ADMINS_ONLY;

    /** role → action → allowed, with DEFAULT settings (everything "all members" except what the spec makes admin-only). */
    static Stream<Arguments> defaults() {
        Map<GroupAction, boolean[]> t = new EnumMap<>(GroupAction.class);
        //                              OWNER  ADMIN  MEMBER
        t.put(SEND_MESSAGE,           new boolean[]{true,  true,  true });
        t.put(SEND_MEDIA,             new boolean[]{true,  true,  true });
        t.put(SEND_LINKS,             new boolean[]{true,  true,  true });
        t.put(CREATE_POLL,            new boolean[]{true,  true,  true });
        t.put(ADD_MEMBERS,            new boolean[]{true,  true,  true });      // legacy default: everyone
        t.put(EDIT_INFO,              new boolean[]{true,  true,  false});      // legacy default: admins
        t.put(PIN_MESSAGE,            new boolean[]{true,  true,  false});
        t.put(CHANGE_SETTINGS,        new boolean[]{true,  true,  false});
        t.put(DELETE_ANY_MESSAGE,     new boolean[]{true,  true,  false});
        t.put(CREATE_INVITE,          new boolean[]{true,  true,  false});      // "Share invite link: only admins"
        t.put(SHARE_INVITE_LINK,      new boolean[]{true,  true,  false});
        t.put(RESET_INVITE_LINK,      new boolean[]{true,  true,  false});
        t.put(APPROVE_JOIN,           new boolean[]{true,  true,  false});
        t.put(MENTION_EVERYONE,       new boolean[]{true,  true,  false});
        t.put(VIEW_AUDIT_LOG,         new boolean[]{true,  true,  false});
        t.put(TRANSFER_OWNERSHIP,     new boolean[]{true,  false, false});
        t.put(DELETE_GROUP,           new boolean[]{true,  false, false});
        t.put(DEMOTE_ADMIN,           new boolean[]{true,  false, false});
        t.put(PROMOTE_ADMIN,          new boolean[]{true,  false, false});      // adminsCanPromote is off by default
        MemberRole[] roles = {OWNER, ADMIN, MEMBER};
        Stream.Builder<Arguments> out = Stream.builder();
        t.forEach((action, allowed) -> { for (int i = 0; i < 3; i++) out.add(Arguments.of(roles[i], action, allowed[i])); });
        return out.build();
    }

    @ParameterizedTest(name = "default settings: {0} → {1} = {2}")
    @MethodSource("defaults")
    @DisplayName("role × action with default settings")
    void defaultMatrix(MemberRole role, GroupAction action, boolean expected) {
        assertThat(GroupPermissions.can(role, action, null, GroupSettings.defaults())).isEqualTo(expected);
    }

    @Test
    void everyActionIsCoveredByTheMatrix() {
        long covered = defaults().map(a -> a.get()[1]).distinct().count();
        // actions with a target (REMOVE / RESTRICT / BAN) are covered by their own tests below
        assertThat(covered + 3).isEqualTo(GroupAction.values().length);
    }

    @Test
    void membersCannotActOnStaffAndAdminsCannotActOnAdmins() {
        for (GroupAction a : new GroupAction[]{REMOVE_MEMBER, RESTRICT_MEMBER, BAN_MEMBER}) {
            GroupSettings s = GroupSettings.defaults();
            assertThat(GroupPermissions.can(OWNER, a, MEMBER, s)).as("owner→member " + a).isTrue();
            assertThat(GroupPermissions.can(OWNER, a, ADMIN, s)).as("owner→admin " + a).isTrue();
            assertThat(GroupPermissions.can(ADMIN, a, MEMBER, s)).as("admin→member " + a).isTrue();
            assertThat(GroupPermissions.can(ADMIN, a, ADMIN, s)).as("admin→admin " + a).isFalse();
            assertThat(GroupPermissions.can(ADMIN, a, OWNER, s)).as("admin→owner " + a).isFalse();
            assertThat(GroupPermissions.can(MEMBER, a, MEMBER, s)).as("member→member " + a).isFalse();
            assertThat(GroupPermissions.can(MEMBER, a, ADMIN, s)).as("member→admin " + a).isFalse();
        }
    }

    // ─── each knob flipped, one at a time ───

    @Test
    void announcementModeBlocksMembersOnly() {
        GroupSettings s = GroupSettings.builder().sendMode(ADM).build();
        assertThat(GroupPermissions.can(MEMBER, SEND_MESSAGE, null, s)).isFalse();
        assertThat(GroupPermissions.can(ADMIN, SEND_MESSAGE, null, s)).isTrue();
        assertThat(GroupPermissions.can(OWNER, SEND_MESSAGE, null, s)).isTrue();
    }

    @Test
    void v2KnobsGateMembersAndNeverStaff() {
        GroupSettings s = GroupSettings.defaults();
        s.setWhoCanSendMedia(ADM); s.setWhoCanSendLinks(ADM); s.setWhoCanCreatePolls(ADM); s.setWhoCanShareInvite(ADM);
        for (GroupAction a : new GroupAction[]{SEND_MEDIA, SEND_LINKS, CREATE_POLL, SHARE_INVITE_LINK, CREATE_INVITE}) {
            assertThat(GroupPermissions.can(MEMBER, a, null, s)).as("member " + a).isFalse();
            assertThat(GroupPermissions.can(ADMIN, a, null, s)).as("admin " + a).isTrue();
            assertThat(GroupPermissions.can(OWNER, a, null, s)).as("owner " + a).isTrue();
        }
    }

    @Test
    void openingTheInviteLinkToMembersWorks() {
        GroupSettings s = GroupSettings.defaults();
        s.setWhoCanShareInvite(ALL);
        assertThat(GroupPermissions.can(MEMBER, CREATE_INVITE, null, s)).isTrue();
        assertThat(GroupPermissions.can(MEMBER, SHARE_INVITE_LINK, null, s)).isTrue();
        // …but resetting (revoking everyone's links) stays admin-only whatever the setting
        assertThat(GroupPermissions.can(MEMBER, RESET_INVITE_LINK, null, s)).isFalse();
    }

    @Test
    void legacyKnobsStillWork() {
        GroupSettings s = GroupSettings.builder().whoCanAddMembers(ADM).whoCanEditInfo(ALL).whoCanPin(ALL).adminsCanPromote(true).build();
        assertThat(GroupPermissions.can(MEMBER, ADD_MEMBERS, null, s)).isFalse();
        assertThat(GroupPermissions.can(MEMBER, EDIT_INFO, null, s)).isTrue();
        assertThat(GroupPermissions.can(MEMBER, PIN_MESSAGE, null, s)).isTrue();
        assertThat(GroupPermissions.can(ADMIN, PROMOTE_ADMIN, MEMBER, s)).isTrue();
        assertThat(GroupPermissions.can(ADMIN, PROMOTE_ADMIN, ADMIN, s)).isFalse();
    }

    // ─── defaults by group size (§7.3) ───

    @Test
    void sizeBasedDefaults() {
        GroupSettings small = GroupSettings.defaultsFor(10, 32, 257, HistoryMode.OFF);
        assertThat(small.getWhoCanEditInfo()).isEqualTo(ALL);
        assertThat(small.getWhoCanAddMembers()).isEqualTo(ALL);
        GroupSettings middle = GroupSettings.defaultsFor(100, 32, 257, HistoryMode.OFF);
        assertThat(middle.getWhoCanEditInfo()).isEqualTo(ADM);
        assertThat(middle.getWhoCanAddMembers()).isEqualTo(ALL);
        GroupSettings large = GroupSettings.defaultsFor(300, 32, 257, HistoryMode.OFF);
        assertThat(large.getWhoCanEditInfo()).isEqualTo(ADM);
        assertThat(large.getWhoCanAddMembers()).isEqualTo(ADM);
        assertThat(small.effShareInvite()).isEqualTo(ADM);          // invite link: only admins at every size
        assertThat(small.effHistoryMode()).isEqualTo(HistoryMode.OFF);
        assertThat(GroupSettings.defaultsFor(32, 32, 257, HistoryMode.ALL).getWhoCanEditInfo()).isEqualTo(ALL);   // 32 = "under 33"
        assertThat(GroupSettings.defaultsFor(33, 32, 257, HistoryMode.ALL).getWhoCanEditInfo()).isEqualTo(ADM);
    }

    @Test
    void legacyGroupsKeepTheirHistoryBehaviour() {
        GroupSettings legacyVisible = GroupSettings.defaults();                   // no historyMode, boolean default true
        assertThat(legacyVisible.effHistoryMode()).isEqualTo(HistoryMode.ALL);
        GroupSettings legacyHidden = GroupSettings.builder().historyVisibleToNewMembers(false).build();
        assertThat(legacyHidden.effHistoryMode()).isEqualTo(HistoryMode.OFF);
    }

    // ─── PATCH semantics: stale clients cannot reset v2 knobs ───

    @Test
    void patchWithoutV2KnobsKeepsThem() {
        GroupSettings current = GroupSettings.defaults();
        current.setWhoCanSendMedia(ADM);
        current.setRequireJoinApproval(true);
        current.setNewMemberRestrictMinutes(30);
        current.setHistoryMode(HistoryMode.LAST_50);

        GroupSettings oldClient = GroupSettings.builder().slowModeSeconds(10).sendMode(ADM).build();   // knows only the legacy knobs
        GroupSettings merged = current.mergedWith(oldClient);

        assertThat(merged.getSlowModeSeconds()).isEqualTo(10);                    // legacy knobs: replaced as before
        assertThat(merged.getSendMode()).isEqualTo(ADM);
        assertThat(merged.effSendMedia()).isEqualTo(ADM);                          // v2 knobs: untouched
        assertThat(merged.effRequireJoinApproval()).isTrue();
        assertThat(merged.effNewMemberRestrictMinutes()).isEqualTo(30);
        assertThat(merged.effHistoryMode()).isEqualTo(HistoryMode.LAST_50);
    }

    @Test
    void patchWithV2KnobsChangesThem() {
        GroupSettings current = GroupSettings.defaults();
        current.setWhoCanSendLinks(ADM);
        GroupSettings in = GroupSettings.builder().build();
        in.setWhoCanSendLinks(ALL);
        in.setRequireJoinApproval(false);
        GroupSettings merged = current.mergedWith(in);
        assertThat(merged.effSendLinks()).isEqualTo(ALL);
        assertThat(merged.effRequireJoinApproval()).isFalse();
        assertThat(current.mergedWith(null)).isSameAs(current);
    }
}
