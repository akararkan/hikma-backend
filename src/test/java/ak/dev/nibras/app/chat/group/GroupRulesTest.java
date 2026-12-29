package ak.dev.nibras.app.chat.group;

import ak.dev.nibras.app.chat.dto.GroupSettings;
import ak.dev.nibras.app.chat.enums.MemberRole;
import ak.dev.nibras.app.chat.enums.MemberScope;
import ak.dev.nibras.app.chat.enums.MemberStatus;
import ak.dev.nibras.app.chat.group.GroupRules.AddFacts;
import ak.dev.nibras.app.chat.group.GroupRules.AddOutcome;
import ak.dev.nibras.app.chat.group.GroupRules.AddPreference;
import ak.dev.nibras.app.chat.group.GroupRules.MemberFact;
import ak.dev.nibras.app.chat.group.GroupRules.SendDenial;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** Every rule of the group spec that is a decision, tested as a table — no Spring, no database. */
class GroupRulesTest {

    static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 19, 12, 0);
    static final GroupProperties PROPS = new GroupProperties();

    static GroupSettings settings(MemberScope media, MemberScope links, MemberScope polls, MemberScope send, Integer newbie) {
        GroupSettings s = GroupSettings.builder().sendMode(send).build();
        s.setWhoCanSendMedia(media); s.setWhoCanSendLinks(links); s.setWhoCanCreatePolls(polls); s.setNewMemberRestrictMinutes(newbie);
        return s;
    }
    static final MemberScope ALL = MemberScope.ALL_MEMBERS, ADM = MemberScope.ADMINS_ONLY;

    // ─────────────────────────────────────────────────────────────────────
    //  Sending: role × status × settings × what is being sent
    // ─────────────────────────────────────────────────────────────────────

    static Stream<Arguments> sendTable() {
        GroupSettings open = settings(ALL, ALL, ALL, ALL, 0);
        GroupSettings noMedia = settings(ADM, ALL, ALL, ALL, 0);
        GroupSettings noLinks = settings(ALL, ADM, ALL, ALL, 0);
        GroupSettings noPolls = settings(ALL, ALL, ADM, ALL, 0);
        GroupSettings announce = settings(ALL, ALL, ALL, ADM, 0);
        GroupSettings newbies = settings(ALL, ALL, ALL, ALL, 60);
        LocalDateTime joinedJustNow = NOW.minusMinutes(5), joinedLongAgo = NOW.minusDays(3);
        return Stream.of(
                // role, status, settings, joined, type, link, everyone, expected
                Arguments.of(MemberRole.MEMBER, MemberStatus.ACTIVE, open, joinedLongAgo, "TEXT", false, false, null),
                Arguments.of(MemberRole.MEMBER, MemberStatus.ACTIVE, open, joinedLongAgo, "IMAGE", true, false, null),
                Arguments.of(MemberRole.MEMBER, MemberStatus.LEFT, open, joinedLongAgo, "TEXT", false, false, SendDenial.NOT_A_MEMBER),
                Arguments.of(MemberRole.MEMBER, MemberStatus.REMOVED, open, joinedLongAgo, "TEXT", false, false, SendDenial.NOT_A_MEMBER),
                Arguments.of(MemberRole.MEMBER, MemberStatus.RESTRICTED, open, joinedLongAgo, "TEXT", false, false, SendDenial.READ_ONLY),
                // announcement mode: members cannot send, admins and owner can
                Arguments.of(MemberRole.MEMBER, MemberStatus.ACTIVE, announce, joinedLongAgo, "TEXT", false, false, SendDenial.ANNOUNCEMENT_MODE),
                Arguments.of(MemberRole.ADMIN, MemberStatus.ACTIVE, announce, joinedLongAgo, "TEXT", false, false, null),
                Arguments.of(MemberRole.OWNER, MemberStatus.ACTIVE, announce, joinedLongAgo, "VOICE", false, false, null),
                // media permission covers voice, files, locations — and not text
                Arguments.of(MemberRole.MEMBER, MemberStatus.ACTIVE, noMedia, joinedLongAgo, "VOICE", false, false, SendDenial.MEDIA_ADMINS_ONLY),
                Arguments.of(MemberRole.MEMBER, MemberStatus.ACTIVE, noMedia, joinedLongAgo, "FILE", false, false, SendDenial.MEDIA_ADMINS_ONLY),
                Arguments.of(MemberRole.MEMBER, MemberStatus.ACTIVE, noMedia, joinedLongAgo, "LOCATION", false, false, SendDenial.MEDIA_ADMINS_ONLY),
                Arguments.of(MemberRole.MEMBER, MemberStatus.ACTIVE, noMedia, joinedLongAgo, "LIVE_LOCATION", false, false, SendDenial.MEDIA_ADMINS_ONLY),
                Arguments.of(MemberRole.MEMBER, MemberStatus.ACTIVE, noMedia, joinedLongAgo, "TEXT", false, false, null),
                Arguments.of(MemberRole.ADMIN, MemberStatus.ACTIVE, noMedia, joinedLongAgo, "IMAGE", false, false, null),
                // links
                Arguments.of(MemberRole.MEMBER, MemberStatus.ACTIVE, noLinks, joinedLongAgo, "TEXT", true, false, SendDenial.LINKS_ADMINS_ONLY),
                Arguments.of(MemberRole.OWNER, MemberStatus.ACTIVE, noLinks, joinedLongAgo, "TEXT", true, false, null),
                // polls
                Arguments.of(MemberRole.MEMBER, MemberStatus.ACTIVE, noPolls, joinedLongAgo, "POLL", false, false, SendDenial.POLLS_ADMINS_ONLY),
                Arguments.of(MemberRole.ADMIN, MemberStatus.ACTIVE, noPolls, joinedLongAgo, "POLL", false, false, null),
                // @everyone is admins-only, always
                Arguments.of(MemberRole.MEMBER, MemberStatus.ACTIVE, open, joinedLongAgo, "TEXT", false, true, SendDenial.EVERYONE_ADMINS_ONLY),
                Arguments.of(MemberRole.ADMIN, MemberStatus.ACTIVE, open, joinedLongAgo, "TEXT", false, true, null),
                // newcomer limit: first N minutes, links and media only, staff exempt
                Arguments.of(MemberRole.MEMBER, MemberStatus.ACTIVE, newbies, joinedJustNow, "TEXT", true, false, SendDenial.NEWCOMER_LIMIT),
                Arguments.of(MemberRole.MEMBER, MemberStatus.ACTIVE, newbies, joinedJustNow, "IMAGE", false, false, SendDenial.NEWCOMER_LIMIT),
                Arguments.of(MemberRole.MEMBER, MemberStatus.ACTIVE, newbies, joinedJustNow, "TEXT", false, false, null),
                Arguments.of(MemberRole.MEMBER, MemberStatus.ACTIVE, newbies, joinedLongAgo, "IMAGE", true, false, null),
                Arguments.of(MemberRole.ADMIN, MemberStatus.ACTIVE, newbies, joinedJustNow, "IMAGE", true, false, null));
    }

    @ParameterizedTest(name = "{0}/{1} sends {4} link={5} everyone={6} → {7}")
    @MethodSource("sendTable")
    @DisplayName("send matrix: role × status × settings × content")
    void sendMatrix(MemberRole role, MemberStatus status, GroupSettings s, LocalDateTime joined, String type,
                    boolean link, boolean everyone, SendDenial expected) {
        Optional<SendDenial> got = GroupRules.checkSend(role, status, s, joined, NOW, type, link, everyone);
        assertThat(got.orElse(null)).isEqualTo(expected);
    }

    @Test
    void linkAndEveryoneDetection() {
        assertThat(GroupRules.containsLink("see https://example.com/a")).isTrue();
        assertThat(GroupRules.containsLink("www.example.org")).isTrue();
        assertThat(GroupRules.containsLink("بۆ زانیاری سەردانی khi.krd بکە")).isTrue();
        assertThat(GroupRules.containsLink("plain words, no link. Another sentence.")).isFalse();
        assertThat(GroupRules.mentionsEveryone("hey @everyone look")).isTrue();
        assertThat(GroupRules.mentionsEveryone("@ALL meeting")).isTrue();
        assertThat(GroupRules.mentionsEveryone("mail me at a@allison.com")).isFalse();      // not a whole-word mention
        assertThat(GroupRules.mentionsEveryone("@everyoneelse")).isFalse();
        assertThat(GroupRules.mentionsEveryone("@سارا hello")).isFalse();
    }

    // ─────────────────────────────────────────────────────────────────────
    //  Adding people (the "who can add me" setting)
    // ─────────────────────────────────────────────────────────────────────

    static AddFacts f(boolean exists, boolean blocked, boolean banned, boolean full, MemberStatus ex, boolean pending,
                      AddPreference pref, boolean friend) {
        return new AddFacts(exists, blocked, banned, full, ex, pending, pref, friend, false);
    }

    static Stream<Arguments> addTable() {
        return Stream.of(
                Arguments.of("everyone setting → add", f(true, false, false, false, null, false, AddPreference.EVERYONE, false), AddOutcome.ADD),
                Arguments.of("friends setting, inviter is friend → add", f(true, false, false, false, null, false, AddPreference.FRIENDS, true), AddOutcome.ADD),
                Arguments.of("friends setting, stranger → invitation", f(true, false, false, false, null, false, AddPreference.FRIENDS, false), AddOutcome.INVITE),
                Arguments.of("nobody setting → invitation (their choice to accept)", f(true, false, false, false, null, false, AddPreference.NOBODY, true), AddOutcome.INVITE),
                Arguments.of("blocked either way → neutral refusal", f(true, true, false, false, null, false, AddPreference.EVERYONE, true), AddOutcome.REFUSE_NEUTRAL),
                Arguments.of("banned → neutral refusal", f(true, false, true, false, null, false, AddPreference.EVERYONE, true), AddOutcome.REFUSE_NEUTRAL),
                Arguments.of("unknown user → neutral refusal", f(false, false, false, false, null, false, AddPreference.EVERYONE, true), AddOutcome.REFUSE_NEUTRAL),
                Arguments.of("already active", f(true, false, false, false, MemberStatus.ACTIVE, false, AddPreference.EVERYONE, true), AddOutcome.ALREADY),
                Arguments.of("restricted is not silently re-added", f(true, false, false, false, MemberStatus.RESTRICTED, false, AddPreference.EVERYONE, true), AddOutcome.ALREADY),
                Arguments.of("invitation already open", f(true, false, false, false, null, true, AddPreference.EVERYONE, true), AddOutcome.ALREADY),
                Arguments.of("group full", f(true, false, false, true, null, false, AddPreference.EVERYONE, true), AddOutcome.GROUP_FULL),
                Arguments.of("left earlier → needs THEIR confirmation even on 'everyone'", f(true, false, false, false, MemberStatus.LEFT, false, AddPreference.EVERYONE, true), AddOutcome.CONFIRM_REJOIN),
                Arguments.of("removed earlier, friend → plain add (they were removed, not their choice)", f(true, false, false, false, MemberStatus.REMOVED, false, AddPreference.FRIENDS, true), AddOutcome.ADD),
                Arguments.of("block wins over everything", f(true, true, true, true, MemberStatus.LEFT, true, AddPreference.EVERYONE, true), AddOutcome.REFUSE_NEUTRAL));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("addTable")
    void addOutcomes(String name, AddFacts facts, AddOutcome expected) {
        assertThat(GroupRules.decideAdd(facts)).isEqualTo(expected);
    }

    @Test
    void addPreferenceParsingIsForgiving() {
        assertThat(AddPreference.parse("everyone")).isEqualTo(AddPreference.EVERYONE);
        assertThat(AddPreference.parse(" Nobody ")).isEqualTo(AddPreference.NOBODY);
        assertThat(AddPreference.parse(null)).isEqualTo(AddPreference.FRIENDS);   // the spec default
        assertThat(AddPreference.parse("garbage")).isEqualTo(AddPreference.FRIENDS);
    }

    // ─────────────────────────────────────────────────────────────────────
    //  Owner succession
    // ─────────────────────────────────────────────────────────────────────

    static MemberFact m(UUID id, MemberRole r, MemberStatus s, int daysAgo) {
        return new MemberFact(id, r, s, NOW.minusDays(daysAgo));
    }

    @Test
    void successionPrefersLongestServingAdminThenLongestServingMember() {
        UUID owner = UUID.randomUUID(), adminOld = UUID.randomUUID(), adminNew = UUID.randomUUID(), memberOld = UUID.randomUUID();
        List<MemberFact> all = List.of(m(owner, MemberRole.OWNER, MemberStatus.ACTIVE, 100), m(adminNew, MemberRole.ADMIN, MemberStatus.ACTIVE, 10),
                m(adminOld, MemberRole.ADMIN, MemberStatus.ACTIVE, 50), m(memberOld, MemberRole.MEMBER, MemberStatus.ACTIVE, 90));
        assertThat(GroupRules.chooseSuccessor(owner, all)).contains(adminOld);   // an admin beats a longer-serving plain member

        List<MemberFact> noAdmins = List.of(m(owner, MemberRole.OWNER, MemberStatus.ACTIVE, 100), m(memberOld, MemberRole.MEMBER, MemberStatus.ACTIVE, 90),
                m(UUID.randomUUID(), MemberRole.MEMBER, MemberStatus.ACTIVE, 5));
        assertThat(GroupRules.chooseSuccessor(owner, noAdmins)).contains(memberOld);
    }

    @Test
    void successionIgnoresLeftRemovedRestrictedAndTheLeavingOwner() {
        UUID owner = UUID.randomUUID(), left = UUID.randomUUID(), removed = UUID.randomUUID(), restricted = UUID.randomUUID(), ok = UUID.randomUUID();
        List<MemberFact> all = List.of(m(owner, MemberRole.OWNER, MemberStatus.ACTIVE, 200), m(left, MemberRole.ADMIN, MemberStatus.LEFT, 150),
                m(removed, MemberRole.ADMIN, MemberStatus.REMOVED, 140), m(restricted, MemberRole.MEMBER, MemberStatus.RESTRICTED, 130),
                m(ok, MemberRole.MEMBER, MemberStatus.ACTIVE, 1));
        assertThat(GroupRules.chooseSuccessor(owner, all)).contains(ok);
    }

    @Test
    void emptyGroupHasNoSuccessor() {
        UUID owner = UUID.randomUUID();
        assertThat(GroupRules.chooseSuccessor(owner, List.of(m(owner, MemberRole.OWNER, MemberStatus.ACTIVE, 5)))).isEmpty();
        assertThat(GroupRules.chooseSuccessor(owner, List.of())).isEmpty();
    }

    @Test
    void successionTieBreaksDeterministically() {
        UUID owner = UUID.randomUUID();
        UUID a = UUID.fromString("00000000-0000-0000-0000-00000000000a"), b = UUID.fromString("00000000-0000-0000-0000-00000000000b");
        List<MemberFact> all = List.of(m(owner, MemberRole.OWNER, MemberStatus.ACTIVE, 9), m(b, MemberRole.MEMBER, MemberStatus.ACTIVE, 3), m(a, MemberRole.MEMBER, MemberStatus.ACTIVE, 3));
        assertThat(GroupRules.chooseSuccessor(owner, all)).contains(a);
        assertThat(GroupRules.chooseSuccessor(owner, all.reversed())).contains(a);
    }

    // ─────────────────────────────────────────────────────────────────────
    //  History rule
    // ─────────────────────────────────────────────────────────────────────

    @Test
    void historyFloorPerMode() {
        List<Long> newest = java.util.stream.LongStream.iterate(1_000, x -> x - 1).limit(80).boxed().toList();   // 1000, 999, …, 921
        assertThat(GroupRules.historyFloor(HistoryMode.ALL, newest, 1_000)).isZero();
        assertThat(GroupRules.historyFloor(HistoryMode.OFF, newest, 1_000)).isEqualTo(1_001);                     // only what comes after the join
        assertThat(GroupRules.historyFloor(HistoryMode.LAST_50, newest, 1_000)).isEqualTo(951);                   // the 50th newest id
        assertThat(GroupRules.historyFloor(HistoryMode.LAST_50, List.of(30L, 20L, 10L), 30)).isEqualTo(10);        // fewer than 50 exist: all of them
        assertThat(GroupRules.historyFloor(HistoryMode.LAST_50, List.of(), 0)).isZero();
        assertThat(GroupRules.historyFloor(null, newest, 1_000)).isZero();                                       // legacy groups: unchanged
    }

    // ─────────────────────────────────────────────────────────────────────
    //  Edit / delete windows
    // ─────────────────────────────────────────────────────────────────────

    @Test
    void editAndDeleteWindows() {
        Instant t0 = Instant.parse("2026-12-19T10:00:00Z");
        assertThat(GroupRules.withinEditWindow(t0, t0.plusSeconds(15 * 60), 15)).isTrue();          // exactly at the limit
        assertThat(GroupRules.withinEditWindow(t0, t0.plusSeconds(15 * 60 + 1), 15)).isFalse();
        assertThat(GroupRules.withinEditWindow(t0, t0.plusSeconds(10_000_000), 0)).isTrue();         // 0 = unlimited
        assertThat(GroupRules.withinEditWindow(null, t0, 15)).isTrue();                              // unknown age never blocks
        assertThat(GroupRules.withinDeleteWindow(t0, t0.plusSeconds(48 * 3600), 48)).isTrue();
        assertThat(GroupRules.withinDeleteWindow(t0, t0.plusSeconds(48 * 3600 + 1), 48)).isFalse();
        assertThat(GroupRules.withinDeleteWindow(t0, t0.plusSeconds(10_000_000), 0)).isTrue();
    }

    // ─────────────────────────────────────────────────────────────────────
    //  Settings and text validation
    // ─────────────────────────────────────────────────────────────────────

    @Test
    void slowModeAcceptsOnlyThePresets() {
        for (int ok : new int[]{0, 10, 30, 60, 300}) {
            GroupSettings s = GroupSettings.builder().slowModeSeconds(ok).build();
            assertThat(GroupRules.validateSettings(s, PROPS)).as("slow " + ok).isEmpty();
        }
        for (int bad : new int[]{1, 5, 45, 301, 3600, -1}) {
            GroupSettings s = GroupSettings.builder().slowModeSeconds(bad).build();
            assertThat(GroupRules.validateSettings(s, PROPS)).as("slow " + bad).contains("SLOW_MODE_VALUE");
        }
    }

    @Test
    void newMemberLimitBounds() {
        GroupSettings s = GroupSettings.builder().build();
        s.setNewMemberRestrictMinutes(1_440);
        assertThat(GroupRules.validateSettings(s, PROPS)).isEmpty();
        s.setNewMemberRestrictMinutes(1_441);
        assertThat(GroupRules.validateSettings(s, PROPS)).contains("NEW_MEMBER_LIMIT_VALUE");
        s.setNewMemberRestrictMinutes(-5);
        assertThat(GroupRules.validateSettings(s, PROPS)).contains("NEW_MEMBER_LIMIT_VALUE");
    }

    @Test
    void groupNameAndDescriptionLimitsCountCodePointsNotBytes() {
        assertThat(GroupRules.validName("A", PROPS)).isTrue();
        assertThat(GroupRules.validName("   ", PROPS)).isFalse();
        assertThat(GroupRules.validName(null, PROPS)).isFalse();
        assertThat(GroupRules.validName("ك".repeat(64), PROPS)).isTrue();          // 64 Arabic letters (128 bytes) are fine
        assertThat(GroupRules.validName("ك".repeat(65), PROPS)).isFalse();
        assertThat(GroupRules.validName("  " + "x".repeat(64) + "  ", PROPS)).isTrue();   // trimmed before counting
        assertThat(GroupRules.validDescription(null, PROPS)).isTrue();
        assertThat(GroupRules.validDescription("ڕ".repeat(500), PROPS)).isTrue();
        assertThat(GroupRules.validDescription("ڕ".repeat(501), PROPS)).isFalse();
    }

    @Test
    void mediaTypeClassification() {
        for (String t : List.of("IMAGE", "VIDEO", "VOICE", "AUDIO", "AUDIO_FILE", "GIF", "FILE", "VIDEO_NOTE", "LOCATION", "LIVE_LOCATION")) {
            assertThat(GroupRules.isMediaType(t)).as(t).isTrue();
        }
        for (String t : java.util.Arrays.asList("TEXT", "POLL", "CONTACT", "SYSTEM", "STICKER", null)) {
            assertThat(GroupRules.isMediaType(t)).as(String.valueOf(t)).isFalse();
        }
    }
}
