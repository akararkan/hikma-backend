package ak.dev.nibras.app.chat.group;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The group store's SQL against the LOCAL development database, inside ONE transaction that is always rolled back —
 * nothing persists. Skipped when the database or migration 018 is absent. Proves what mocks cannot: the atomic
 * decide-once updates, the invitation re-open rule, the one-statement mention badge, the audit window and the
 * preference lookup against the real tables.
 */
class GroupStoreIT {

    DataSourceTransactionManager tm;
    TransactionStatus tx;
    NamedParameterJdbcTemplate jdbc;
    GroupStore store;
    final UUID cid = UUID.randomUUID(), owner = UUID.randomUUID(), alice = UUID.randomUUID(), bob = UUID.randomUUID(), carol = UUID.randomUUID();

    @BeforeEach
    void open() {
        try {
            DriverManagerDataSource ds = new DriverManagerDataSource(
                    System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/irc"),
                    System.getenv().getOrDefault("DB_USERNAME", "khi"), System.getenv().getOrDefault("DB_PASSWORD", ""));
            ds.getConnection().close();
            tm = new DataSourceTransactionManager(ds);
            jdbc = new NamedParameterJdbcTemplate(ds);
            Integer n = jdbc.getJdbcTemplate().queryForObject("SELECT count(*) FROM information_schema.tables WHERE table_name IN "
                    + "('chat_group_bans','chat_group_join_requests','chat_group_invitations','chat_group_audit','chat_user_preferences')", Integer.class);
            Assumptions.assumeTrue(n != null && n == 5, "migration 018 / chat preferences not applied in this database");
            tx = tm.getTransaction(new DefaultTransactionDefinition());
            store = new GroupStore(jdbc);
            jdbc.update("INSERT INTO conversations (id, type, owner_id, member_count, created_at, updated_at) VALUES (:c,'GROUP',:o,3, now(), now())",
                    new MapSqlParameterSource("c", cid).addValue("o", owner));
            for (UUID u : List.of(owner, alice, bob, carol)) member(u, "ACTIVE");
        } catch (java.sql.SQLException | org.springframework.jdbc.CannotGetJdbcConnectionException e) {
            Assumptions.abort("no local database: " + e.getMessage());
        }
    }

    void member(UUID u, String status) {
        jdbc.update("""
                INSERT INTO conversation_members (conversation_id, user_id, role, status, joined_at, created_at, updated_at,
                       last_read_message_id, unread_count, archived, pinned)
                VALUES (:c,:u,'MEMBER',:s, now(), now(), now(), 0, 0, false, false)
                """, new MapSqlParameterSource("c", cid).addValue("u", u).addValue("s", status));
    }

    @AfterEach
    void rollback() { if (tx != null) tm.rollback(tx); }

    @Test
    @DisplayName("bans: ban, check, list, unban — and re-banning is an update, not an error")
    void bans() {
        assertThat(store.isBanned(cid, alice)).isFalse();
        store.ban(cid, alice, owner, "spam");
        store.ban(cid, alice, owner, "still spam");
        assertThat(store.isBanned(cid, alice)).isTrue();
        assertThat(store.bannedAmong(cid, List.of(alice, bob))).containsExactly(alice);
        assertThat(store.bans(cid)).singleElement().satisfies(b -> assertThat(b.reason()).isEqualTo("still spam"));
        assertThat(store.unban(cid, alice)).isTrue();
        assertThat(store.unban(cid, alice)).isFalse();
        assertThat(store.isBanned(cid, alice)).isFalse();
        assertThat(store.bannedAmong(cid, List.of())).isEmpty();
    }

    @Test
    @DisplayName("join requests: open once, decide exactly once, can be re-opened after a decision")
    void joinRequests() {
        UUID invite = UUID.randomUUID();
        assertThat(store.openJoinRequest(cid, alice, invite)).isTrue();
        assertThat(store.openJoinRequest(cid, alice, invite)).as("a second ask while pending is a no-op").isFalse();
        assertThat(store.pendingRequestCount(cid)).isEqualTo(1);
        assertThat(store.pendingRequests(cid, 10)).extracting(GroupStore.JoinRequestRow::userId).containsExactly(alice);
        assertThat(store.requestStatus(cid, alice)).contains("PENDING");

        assertThat(store.decideRequest(cid, alice, "APPROVED", owner)).isTrue();
        assertThat(store.decideRequest(cid, alice, "DECLINED", owner)).as("already decided: the second admin loses the race").isFalse();
        assertThat(store.requestStatus(cid, alice)).contains("APPROVED");
        assertThat(store.pendingRequestCount(cid)).isZero();

        assertThat(store.openJoinRequest(cid, alice, invite)).as("after a decision the person may ask again").isTrue();
        assertThat(store.requestStatus(cid, alice)).contains("PENDING");
        assertThat(store.decideRequest(cid, bob, "APPROVED", owner)).as("no such request").isFalse();
    }

    @Test
    @DisplayName("invitations: one open at a time, accepted once, expired ones can be re-sent")
    void invitations() {
        LocalDateTime in3days = LocalDateTime.now().plusDays(3);
        assertThat(store.openInvitation(cid, alice, owner, "INVITE", in3days)).isTrue();
        assertThat(store.openInvitation(cid, alice, bob, "INVITE", in3days)).as("still pending → not re-sent").isFalse();
        assertThat(store.hasPendingInvitation(cid, alice)).isTrue();
        assertThat(store.pendingInvitationsFor(alice)).singleElement().satisfies(i -> {
            assertThat(i.inviterId()).isEqualTo(owner);
            assertThat(i.kind()).isEqualTo("INVITE");
        });
        assertThat(store.decideInvitation(cid, alice, "ACCEPTED")).isTrue();
        assertThat(store.decideInvitation(cid, alice, "ACCEPTED")).as("accepting twice").isFalse();
        assertThat(store.hasPendingInvitation(cid, alice)).isFalse();
        assertThat(store.openInvitation(cid, alice, owner, "REJOIN", in3days)).as("after a decision a new one may be sent").isTrue();
        assertThat(store.invitationOf(cid, alice)).get().satisfies(i -> assertThat(i.kind()).isEqualTo("REJOIN"));
    }

    @Test
    @DisplayName("an expired invitation cannot be accepted, is swept to EXPIRED, and may be replaced")
    void expiredInvitations() {
        store.openInvitation(cid, bob, owner, "INVITE", LocalDateTime.now().minusMinutes(1));   // already past its 3 days
        assertThat(store.hasPendingInvitation(cid, bob)).isFalse();
        assertThat(store.pendingInvitationsFor(bob)).isEmpty();
        assertThat(store.decideInvitation(cid, bob, "ACCEPTED")).isFalse();
        assertThat(store.expireInvitations()).isGreaterThanOrEqualTo(1);
        assertThat(store.invitationOf(cid, bob)).get().satisfies(i -> assertThat(i.status()).isEqualTo("EXPIRED"));
        assertThat(store.openInvitation(cid, bob, owner, "INVITE", LocalDateTime.now().plusDays(3))).isTrue();
    }

    @Test
    @DisplayName("mention badges: one statement badges the whole set, oldest mention is kept, reading clears")
    void mentionBadges() {
        store.bumpMentions(cid, List.of(alice, bob), 100L);
        store.bumpMentions(cid, List.of(alice), 200L);
        assertThat(store.counters(cid, alice)).get().satisfies(c -> {
            assertThat(c.mentions()).isEqualTo(2);
            assertThat(c.firstMentionMessageId()).isEqualTo(100L);          // "jump to my mention" goes to the OLDEST unread one
        });
        assertThat(store.counters(cid, bob)).get().satisfies(c -> assertThat(c.mentions()).isEqualTo(1));
        assertThat(store.counters(cid, carol)).get().satisfies(c -> {
            assertThat(c.mentions()).isZero();
            assertThat(c.firstMentionMessageId()).isNull();
        });

        store.clearMentionsUpTo(cid, alice, 150L);                          // read past the first mention only
        assertThat(store.counters(cid, alice)).get().satisfies(c -> assertThat(c.mentions()).isZero());
        store.bumpMentions(cid, List.of(), 300L);                           // empty set: no statement, no error
        assertThat(store.counters(cid, UUID.randomUUID())).isEmpty();
    }

    @Test
    @DisplayName("a left or removed member is not badged")
    void inactiveMembersAreNotBadged() {
        jdbc.update("UPDATE conversation_members SET status='LEFT' WHERE conversation_id=:c AND user_id=:u",
                new MapSqlParameterSource("c", cid).addValue("u", carol));
        store.bumpMentions(cid, List.of(carol, alice), 1L);
        assertThat(store.counters(cid, carol)).get().satisfies(c -> assertThat(c.mentions()).isZero());
        assertThat(store.counters(cid, alice)).get().satisfies(c -> assertThat(c.mentions()).isEqualTo(1));
    }

    @Test
    @DisplayName("mentions-only members, cursors and member counts")
    void membersAndCursors() {
        store.setMentionsOnly(cid, bob, true);
        assertThat(store.mentionsOnlyMembers(cid)).containsExactly(bob);
        jdbc.update("UPDATE conversation_members SET last_read_message_id=500, last_delivered_message_id=700 WHERE conversation_id=:c AND user_id=:u",
                new MapSqlParameterSource("c", cid).addValue("u", alice));
        assertThat(store.cursors(cid)).filteredOn(c -> c.userId().equals(alice)).singleElement().satisfies(c -> {
            assertThat(c.lastRead()).isEqualTo(500);
            assertThat(c.lastDelivered()).isEqualTo(700);
        });
        assertThat(store.readableMemberCount(cid)).isEqualTo(4);
        assertThat(store.memberBriefs(cid)).hasSize(4);
        store.markQuietLeft(cid, bob, true);
        assertThat(jdbc.queryForObject("SELECT quiet_left FROM conversation_members WHERE conversation_id=:c AND user_id=:u",
                new MapSqlParameterSource("c", cid).addValue("u", bob), Boolean.class)).isTrue();
    }

    @Test
    @DisplayName("audit: append, page newest-first, bounded by the retention window, purge")
    void audit() {
        store.audit(cid, owner, "MEMBER_REMOVED", alice, "{\"reason\":\"spam\"}");
        store.audit(cid, owner, "SETTINGS_CHANGED", null, "{}");
        store.audit(cid, owner, "MEMBER_BANNED", bob, "{}");
        List<GroupStore.AuditRow> page = store.auditPage(cid, null, 10, LocalDateTime.now().minusDays(90));
        assertThat(page).extracting(GroupStore.AuditRow::action).containsExactly("MEMBER_BANNED", "SETTINGS_CHANGED", "MEMBER_REMOVED");
        assertThat(page.get(2).detailsJson()).contains("spam");
        assertThat(store.auditPage(cid, page.get(0).id(), 10, LocalDateTime.now().minusDays(90))).hasSize(2);   // keyset paging
        assertThat(store.auditPage(cid, null, 1, LocalDateTime.now().minusDays(90))).hasSize(1);
        assertThat(store.auditPage(cid, null, 10, LocalDateTime.now().plusDays(1))).as("outside the retention window").isEmpty();
        jdbc.update("UPDATE chat_group_audit SET created_at = now() - interval '100 days' WHERE conversation_id=:c AND action='MEMBER_REMOVED'",
                new MapSqlParameterSource("c", cid));
        assertThat(store.purgeAudit(LocalDateTime.now().minusDays(90))).isGreaterThanOrEqualTo(1);
        assertThat(store.auditPage(cid, null, 10, LocalDateTime.now().minusDays(365))).extracting(GroupStore.AuditRow::action)
                .doesNotContain("MEMBER_REMOVED");
    }

    @Test
    @DisplayName("who can add me: no row → the spec default FRIENDS; a stored value is honoured")
    void whoCanAddMe() {
        UUID nobody = UUID.randomUUID(), stored = UUID.randomUUID();
        assertThat(store.whoCanAddMe(nobody)).isEqualTo("FRIENDS");
        jdbc.update("INSERT INTO chat_user_preferences (user_id, who_can_add_me) VALUES (:u, 'NOBODY')", new MapSqlParameterSource("u", stored));
        assertThat(store.whoCanAddMe(stored)).isEqualTo("NOBODY");
    }

    @Test
    @DisplayName("invite approval flag and pin expiry")
    void inviteApprovalAndPins() {
        UUID inviteId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO conversation_invites (id, conversation_id, token_hash, created_by_user, use_count, revoked, created_at, updated_at)
                VALUES (:i,:c,'h',:o,0,false, now(), now())
                """, new MapSqlParameterSource("i", inviteId).addValue("c", cid).addValue("o", owner));
        assertThat(store.inviteRequiresApproval(inviteId)).isFalse();
        store.setInviteRequiresApproval(inviteId, true);
        assertThat(store.inviteRequiresApproval(inviteId)).isTrue();
        assertThat(store.inviteRequiresApproval(UUID.randomUUID())).as("unknown link").isFalse();

        for (long mid = 1; mid <= 3; mid++) {
            jdbc.update("INSERT INTO conversation_pins (id, conversation_id, message_id, pinned_by, pinned_at, created_at, updated_at) VALUES (:i,:c,:m,:o, now(), now(), now())",
                    new MapSqlParameterSource("i", UUID.randomUUID()).addValue("c", cid).addValue("m", mid).addValue("o", owner));
        }
        assertThat(store.pinCount(cid)).isEqualTo(3);
        store.setPinExpiry(cid, 1L, LocalDateTime.now().minusMinutes(1));
        assertThat(store.pinCount(cid)).as("an expired pin no longer counts toward the limit").isEqualTo(2);
        assertThat(store.expiredPins(10)).filteredOn(p -> p.conversationId().equals(cid)).extracting(GroupStore.ExpiredPin::messageId).containsExactly(1L);
        store.setPinExpiry(cid, 2L, LocalDateTime.now().plusHours(24));
        assertThat(store.pinCount(cid)).isEqualTo(2);
    }

    @Test
    @DisplayName("group creation counter for the per-day limit")
    void groupCreationCount() {
        assertThat(store.groupsCreatedSince(owner, LocalDateTime.now().minusDays(1))).isEqualTo(1);
        assertThat(store.groupsCreatedSince(owner, LocalDateTime.now().plusDays(1))).isZero();
        assertThat(store.groupsCreatedSince(UUID.randomUUID(), LocalDateTime.now().minusDays(1))).isZero();
    }
}
