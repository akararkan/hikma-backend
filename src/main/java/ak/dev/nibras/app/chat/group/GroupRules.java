package ak.dev.nibras.app.chat.group;

import ak.dev.nibras.app.chat.dto.GroupSettings;
import ak.dev.nibras.app.chat.enums.GroupAction;
import ak.dev.nibras.app.chat.enums.MemberRole;
import ak.dev.nibras.app.chat.enums.MemberStatus;
import ak.dev.nibras.app.chat.permission.GroupPermissions;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The group-chat decision logic as PURE functions (no Spring, no database), so every rule of the spec's §7 is a
 * table-driven unit test: who may send what, add-member outcomes, edit and delete windows, owner succession, the
 * history floor and read-cursor arithmetic. The services only gather facts and apply the answer.
 */
public final class GroupRules {
    private GroupRules() {}

    // ═════════════════════════════════════════════════════════════════════════
    //  Sending (§7.3 permissions, §7.5)
    // ═════════════════════════════════════════════════════════════════════════

    /** Why a send was refused. The codes are stable API: clients map them to localized text. */
    public enum SendDenial {
        NOT_A_MEMBER, READ_ONLY, ANNOUNCEMENT_MODE, MEDIA_ADMINS_ONLY, LINKS_ADMINS_ONLY, POLLS_ADMINS_ONLY,
        NEWCOMER_LIMIT, EVERYONE_ADMINS_ONLY
    }

    /** Message types that carry a file, a recording or a place — governed by "Send media, voice, files". */
    private static final Set<String> MEDIA_TYPES = Set.of(
            "IMAGE", "VIDEO", "VOICE", "AUDIO", "AUDIO_FILE", "GIF", "FILE", "VIDEO_NOTE", "LOCATION", "LIVE_LOCATION");

    private static final Pattern LINK = Pattern.compile(
            "(?iu)(?:\\bhttps?://|\\bwww\\.|\\b[\\p{L}\\p{N}-]{2,}\\.(?:com|net|org|io|app|me|co|krd|iq|info|dev|link|ly|gl|be|tv|xyz)\\b)\\S*");

    public static boolean isMediaType(String type) { return type != null && MEDIA_TYPES.contains(type); }

    public static boolean containsLink(String body) { return body != null && LINK.matcher(body).find(); }

    /** @return empty when the send is allowed. Pure: callers pass facts, not repositories. */
    public static Optional<SendDenial> checkSend(MemberRole role, MemberStatus status, GroupSettings settings,
                                                 LocalDateTime joinedAt, LocalDateTime now,
                                                 String messageType, boolean hasLink, boolean mentionsEveryone) {
        if (status == MemberStatus.LEFT || status == MemberStatus.REMOVED) return Optional.of(SendDenial.NOT_A_MEMBER);
        if (status == MemberStatus.RESTRICTED) return Optional.of(SendDenial.READ_ONLY);
        GroupSettings s = settings == null ? GroupSettings.defaults() : settings;
        if (!GroupPermissions.can(role, GroupAction.SEND_MESSAGE, null, s)) return Optional.of(SendDenial.ANNOUNCEMENT_MODE);

        boolean media = isMediaType(messageType);
        if (media && !GroupPermissions.can(role, GroupAction.SEND_MEDIA, null, s)) return Optional.of(SendDenial.MEDIA_ADMINS_ONLY);
        if ("POLL".equals(messageType) && !GroupPermissions.can(role, GroupAction.CREATE_POLL, null, s)) {
            return Optional.of(SendDenial.POLLS_ADMINS_ONLY);
        }
        if (hasLink && !GroupPermissions.can(role, GroupAction.SEND_LINKS, null, s)) return Optional.of(SendDenial.LINKS_ADMINS_ONLY);
        if (mentionsEveryone && !GroupPermissions.can(role, GroupAction.MENTION_EVERYONE, null, s)) {
            return Optional.of(SendDenial.EVERYONE_ADMINS_ONLY);
        }
        // Newcomers: no links and no media for their first N minutes (spam control). Staff are exempt.
        int minutes = s.effNewMemberRestrictMinutes();
        if (minutes > 0 && role == MemberRole.MEMBER && (media || hasLink) && joinedAt != null
                && now.isBefore(joinedAt.plusMinutes(minutes))) {
            return Optional.of(SendDenial.NEWCOMER_LIMIT);
        }
        return Optional.empty();
    }

    /** {@code @everyone} / {@code @all} / {@code @here}, as a whole word, in any script position. */
    private static final Pattern EVERYONE = Pattern.compile("(?iu)(?<![\\p{L}\\p{N}_])@(everyone|all|here)(?![\\p{L}\\p{N}_])");
    public static boolean mentionsEveryone(String body) { return body != null && EVERYONE.matcher(body).find(); }

    // ═════════════════════════════════════════════════════════════════════════
    //  Editing and deleting (§7.5)
    // ═════════════════════════════════════════════════════════════════════════

    /** Sender edit window. {@code windowMinutes <= 0} means unlimited. */
    public static boolean withinEditWindow(java.time.Instant createdAt, java.time.Instant now, int windowMinutes) {
        if (windowMinutes <= 0 || createdAt == null) return true;
        return !now.isAfter(createdAt.plus(Duration.ofMinutes(windowMinutes)));
    }

    /** Sender "delete for everyone" window. Admin deletes are never time-bound. */
    public static boolean withinDeleteWindow(java.time.Instant createdAt, java.time.Instant now, int windowHours) {
        if (windowHours <= 0 || createdAt == null) return true;
        return !now.isAfter(createdAt.plus(Duration.ofHours(windowHours)));
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  Adding people (§7.4)
    // ═════════════════════════════════════════════════════════════════════════

    public enum AddPreference { EVERYONE, FRIENDS, NOBODY;
        public static AddPreference parse(String raw) {
            if (raw == null) return FRIENDS;
            try { return valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT)); } catch (IllegalArgumentException e) { return FRIENDS; }
        }
    }

    public enum AddOutcome {
        /** Add straight away. */
        ADD,
        /** Their "who can add me" setting blocks it: send a 3-day invitation they can accept or decline. */
        INVITE,
        /** They left earlier: re-adding needs their confirmation (protects people from being pulled back). */
        CONFIRM_REJOIN,
        /** Already in the group (or an open invitation exists): nothing to do. */
        ALREADY,
        /** Refused with a NEUTRAL message — blocked either way, banned, unknown user, or nobody-can-add. Never says which. */
        REFUSE_NEUTRAL,
        /** The group is at its member limit. */
        GROUP_FULL
    }

    public record AddFacts(boolean userExists, boolean blockedEitherWay, boolean banned, boolean groupFull,
                           MemberStatus existingStatus, boolean invitationPending,
                           AddPreference preference, boolean inviterIsFriend, boolean inviterIsStaff) {}

    public static AddOutcome decideAdd(AddFacts f) {
        if (!f.userExists() || f.blockedEitherWay() || f.banned()) return AddOutcome.REFUSE_NEUTRAL;
        if (f.existingStatus() == MemberStatus.ACTIVE || f.existingStatus() == MemberStatus.RESTRICTED) return AddOutcome.ALREADY;
        if (f.invitationPending()) return AddOutcome.ALREADY;
        if (f.groupFull()) return AddOutcome.GROUP_FULL;
        // Someone who LEFT is never silently pulled back, whatever their add-setting says.
        if (f.existingStatus() == MemberStatus.LEFT) return AddOutcome.CONFIRM_REJOIN;
        return switch (f.preference()) {
            case EVERYONE -> AddOutcome.ADD;
            case FRIENDS  -> f.inviterIsFriend() ? AddOutcome.ADD : AddOutcome.INVITE;
            case NOBODY   -> AddOutcome.INVITE;   // an invitation is still allowed: it is THEIR choice to accept
        };
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  Owner succession (§7.1)
    // ═════════════════════════════════════════════════════════════════════════

    public record MemberFact(UUID userId, MemberRole role, MemberStatus status, LocalDateTime joinedAt) {}

    /**
     * Owner leaves and does not pick: the longest-serving ACTIVE admin inherits; failing that the longest-serving ACTIVE
     * member. Empty when nobody is left (the group is then deleted).
     */
    public static Optional<UUID> chooseSuccessor(UUID leavingOwner, Collection<MemberFact> members) {
        Comparator<MemberFact> bySeniority = Comparator.comparing(MemberFact::joinedAt,
                Comparator.nullsLast(Comparator.naturalOrder())).thenComparing(m -> m.userId().toString());
        List<MemberFact> active = members.stream()
                .filter(m -> !m.userId().equals(leavingOwner) && m.status() == MemberStatus.ACTIVE).toList();
        return active.stream().filter(m -> m.role() == MemberRole.ADMIN).min(bySeniority)
                .or(() -> active.stream().filter(m -> m.role() == MemberRole.MEMBER).min(bySeniority))
                .map(MemberFact::userId);
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  History and receipts (§2.6, §7.3)
    // ═════════════════════════════════════════════════════════════════════════

    /**
     * The first message id a NEW member may read. {@code newestIds} is the conversation's message ids, newest first
     * (at most 50 are needed). OFF: only messages after the join. LAST_50: the 50 newest that existed. ALL: everything.
     * Message ids are Snowflakes — they grow with time — so "after the join" is "greater than the newest id now".
     */
    public static long historyFloor(HistoryMode mode, List<Long> newestIds, long lastMessageId) {
        return switch (mode == null ? HistoryMode.ALL : mode) {
            case ALL -> 0L;
            case OFF -> lastMessageId + 1;
            case LAST_50 -> newestIds == null || newestIds.isEmpty() ? 0L
                    : newestIds.get(Math.min(49, newestIds.size() - 1));
        };
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  Settings validation
    // ═════════════════════════════════════════════════════════════════════════

    /** @return a stable error code, or empty when the settings are acceptable. */
    public static Optional<String> validateSettings(GroupSettings s, GroupProperties p) {
        if (s == null) return Optional.empty();
        if (!p.getSlowModeSeconds().contains(s.getSlowModeSeconds())) return Optional.of("SLOW_MODE_VALUE");
        Integer nm = s.getNewMemberRestrictMinutes();
        if (nm != null && (nm < 0 || nm > p.getNewMemberLimitMaxMinutes())) return Optional.of("NEW_MEMBER_LIMIT_VALUE");
        return Optional.empty();
    }

    /** Group name 1..N characters after trimming (code points, so Arabic/Kurdish combining marks count fairly). */
    public static boolean validName(String name, GroupProperties p) {
        if (name == null) return false;
        int n = name.strip().codePointCount(0, name.strip().length());
        return n >= p.getNameMin() && n <= p.getNameMax();
    }

    public static boolean validDescription(String d, GroupProperties p) {
        return d == null || d.strip().codePointCount(0, d.strip().length()) <= p.getDescriptionMax();
    }
}
