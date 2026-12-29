package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.chat.location.LiveLocationStore;
import ak.dev.nibras.app.chat.settings.ChatPreferences;
import ak.dev.nibras.app.chat.settings.ChatPreferencesStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The SQL of the three CH1 stores against the LOCAL development database, inside ONE transaction that is always
 * rolled back — nothing persists. Skipped when the database or migration 017 is absent. Proves what mocks cannot:
 * the compare-and-set transitions, the one-link-per-attachment claim and the live-session CAS.
 */
class ChatStoresIT {

    DataSourceTransactionManager tm;
    TransactionStatus tx;
    NamedParameterJdbcTemplate jdbc;
    ChatAttachmentStore attachments;
    LiveLocationStore live;
    ChatPreferencesStore prefs;

    final UUID user = UUID.randomUUID();
    final UUID other = UUID.randomUUID();
    final UUID conv = UUID.randomUUID();

    @BeforeEach
    void open() {
        try {
            DriverManagerDataSource ds = new DriverManagerDataSource(
                    System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/irc"),
                    System.getenv().getOrDefault("DB_USERNAME", "khi"), System.getenv().getOrDefault("DB_PASSWORD", ""));
            ds.getConnection().close();
            tm = new DataSourceTransactionManager(ds);
            jdbc = new NamedParameterJdbcTemplate(ds);
            Integer n = jdbc.getJdbcTemplate().queryForObject("""
                    SELECT count(*) FROM information_schema.columns WHERE
                      (table_name = 'chat_attachments' AND column_name = 'expires_at') OR table_name IN ('chat_live_location_sessions', 'chat_user_preferences')
                    """, Integer.class);
            Assumptions.assumeTrue(n != null && n >= 3, "migration 017 not applied in this database");
            tx = tm.getTransaction(new DefaultTransactionDefinition());
            attachments = new ChatAttachmentStore(jdbc);
            live = new LiveLocationStore(jdbc);
            prefs = new ChatPreferencesStore(jdbc, new ObjectMapper());
        } catch (java.sql.SQLException | org.springframework.jdbc.CannotGetJdbcConnectionException e) {
            Assumptions.abort("no local database: " + e.getMessage());
        }
    }

    @AfterEach
    void rollback() { if (tx != null) tm.rollback(tx); }

    private UUID declare(AttachmentKind kind) {
        UUID id = UUID.randomUUID();
        attachments.insertDeclared(id, user, conv, kind, "report.pdf", "application/pdf", 500, UUID.randomUUID(), kind.downloadOnly());
        return id;
    }

    // ── attachments: the life cycle ─────────────────────────────────────────

    @Test void theHappyPathMovesThroughTheStatesInOrder() {
        UUID id = declare(AttachmentKind.FILE);
        assertThat(attachments.find(id).orElseThrow().state()).isEqualTo(AttachmentState.UPLOADING);
        assertThat(attachments.markProcessing(id, "uploads/k", null, 480, "application/pdf", null, null, null, null)).isTrue();
        assertThat(attachments.markReady(id, "uploads/k", "application/pdf", 480, "a".repeat(64), null, null, false, "CLEAN")).isTrue();
        ChatAttachment a = attachments.find(id).orElseThrow();
        assertThat(a.state()).isEqualTo(AttachmentState.READY);
        assertThat(a.scanResult()).isEqualTo("CLEAN");
        assertThat(a.readyAt()).isNotNull();
        assertThat(a.sizeBytes()).isEqualTo(480);
    }

    @Test void transitionsAreCompareAndSetSoReplaysAndRacesAreHarmless() {
        UUID id = declare(AttachmentKind.FILE);
        assertThat(attachments.markReady(id, "k", "m", 1, null, null, null, false, "CLEAN")).as("READY needs PROCESSING first").isFalse();
        assertThat(attachments.markProcessing(id, "k", null, 1, "m", null, null, null, null)).isTrue();
        assertThat(attachments.markProcessing(id, "k", null, 1, "m", null, null, null, null)).as("a second complete is a no-op").isFalse();
        assertThat(attachments.markReady(id, "k", "m", 1, null, null, null, false, "CLEAN")).isTrue();
        assertThat(attachments.markReady(id, "k", "m", 1, null, null, null, false, "CLEAN")).as("a duplicate READY is a no-op").isFalse();
        assertThat(attachments.markFailed(id, "X")).as("a READY file cannot become FAILED").isFalse();
        assertThat(attachments.markBlocked(id, "FILE_INFECTED", "INFECTED")).as("but a later scan may block it").isTrue();
        assertThat(attachments.markReady(id, "k", "m", 1, null, null, null, false, "CLEAN")).as("BLOCKED never comes back").isFalse();
    }

    @Test void failedUploadsCanBeRetriedAndCountAttempts() {
        UUID id = declare(AttachmentKind.FILE);
        attachments.markProcessing(id, "k", null, 1, "m", null, null, null, null);
        assertThat(attachments.markFailed(id, "SCAN_UNAVAILABLE")).isTrue();
        assertThat(attachments.find(id).orElseThrow().failCode()).isEqualTo("SCAN_UNAVAILABLE");
        assertThat(attachments.markProcessing(id, "k", null, 1, "m", null, null, null, null)).as("Retry").isTrue();
        assertThat(attachments.find(id).orElseThrow().failCode()).isNull();
        assertThat(attachments.bumpAttempts(id)).isEqualTo(1);
        assertThat(attachments.bumpAttempts(id)).isEqualTo(2);
    }

    @Test void linkingClaimsOnlyReadyOwnUnsentAttachmentsOfTheConversationExactlyOnce() {
        UUID ok = declare(AttachmentKind.IMAGE), notReady = declare(AttachmentKind.IMAGE);
        attachments.markProcessing(ok, "k1", null, 1, "m", null, null, null, null);
        attachments.markReady(ok, "k1", "m", 1, null, null, null, false, "SKIPPED_IMAGE");

        assertThat(attachments.linkToMessage(List.of(ok, notReady), 111L, user, conv, null)).isEqualTo(1);     // only the READY one
        assertThat(attachments.linkToMessage(List.of(ok), 222L, user, conv, null)).as("already sent").isZero();
        assertThat(attachments.linkToMessage(List.of(ok), 333L, other, conv, null)).as("not the uploader").isZero();
        assertThat(attachments.find(ok).orElseThrow().messageId()).isEqualTo(111L);
        assertThat(attachments.findByMessage(111L)).hasSize(1);

        assertThat(attachments.unlinkMessage(111L)).isEqualTo(1);                                              // a failed send frees it again
        assertThat(attachments.linkToMessage(List.of(ok), 444L, user, conv, null)).isEqualTo(1);
    }

    @Test void deletingForEveryoneSchedulesThePurgeAndExpiryFindsDueRows() {
        UUID id = declare(AttachmentKind.FILE);
        attachments.markProcessing(id, "uploads/zz", null, 1, "m", null, null, null, null);
        attachments.markReady(id, "uploads/zz", "m", 1, null, null, null, false, "CLEAN");
        attachments.linkToMessage(List.of(id), 9L, user, conv, Instant.now().minusSeconds(5));                 // disappearing: already due
        assertThat(attachments.findExpired(Instant.now(), 10)).extracting(ChatAttachment::id).contains(id);

        assertThat(attachments.markDeletedByMessage(9L, Instant.now().minusSeconds(1))).isEqualTo(1);
        assertThat(attachments.find(id).orElseThrow().state()).isEqualTo(AttachmentState.DELETED);
        assertThat(attachments.findExpired(Instant.now(), 10)).extracting(ChatAttachment::id).doesNotContain(id);
        assertThat(attachments.findDuePurge(Instant.now(), 10)).extracting(ChatAttachment::id).contains(id);
        attachments.clearStorage(id);
        assertThat(attachments.find(id).orElseThrow().storageKey()).isNull();
        assertThat(attachments.findDuePurge(Instant.now(), 10)).extracting(ChatAttachment::id).doesNotContain(id);
        assertThat(attachments.markDeleted(id, Instant.now())).as("already deleted").isFalse();
    }

    @Test void aForwardedReferenceKeepsTheObjectAliveAfterTheOriginalIsDeleted() {
        UUID id = declare(AttachmentKind.IMAGE);
        String key = "uploads/shared-" + id;
        attachments.markProcessing(id, key, null, 1, "m", null, null, null, null);
        attachments.markReady(id, key, "image/webp", 1, null, null, null, false, "SKIPPED_IMAGE");
        attachments.linkToMessage(List.of(id), 1L, user, conv, null);
        ChatAttachment original = attachments.find(id).orElseThrow();

        UUID target = UUID.randomUUID();
        attachments.insertReference(original, UUID.randomUUID(), other, target, 2L, null);
        assertThat(attachments.findByMessage(2L)).hasSize(1);
        assertThat(attachments.findByMessage(2L).get(0).conversationId()).isEqualTo(target);
        assertThat(attachments.findByMessage(2L).get(0).state()).isEqualTo(AttachmentState.READY);

        assertThat(attachments.countOtherLiveReferences(key, id)).isEqualTo(1);                                // the copy still uses it
        attachments.markDeletedByMessage(2L, Instant.now());
        assertThat(attachments.countOtherLiveReferences(key, id)).isZero();                                    // now nothing does
    }

    @Test void quotaCountsLiveRowsOnlyAndStuckAndAbandonedRowsAreFound() {
        UUID a = declare(AttachmentKind.FILE), b = declare(AttachmentKind.FILE);
        attachments.markProcessing(b, "k", null, 700, "m", null, null, null, null);
        assertThat(attachments.bytesSince(user, Instant.now().minus(Duration.ofHours(1)))).isEqualTo(500 + 700);
        attachments.markFailed(b, "X");
        assertThat(attachments.bytesSince(user, Instant.now().minus(Duration.ofHours(1)))).as("failed uploads do not count").isEqualTo(500);
        assertThat(attachments.bytesSince(user, Instant.now().plusSeconds(60))).isZero();

        assertThat(attachments.findAbandonedUploads(Instant.now().plusSeconds(60), 10)).extracting(ChatAttachment::id).contains(a);
        UUID c = declare(AttachmentKind.FILE);
        attachments.markProcessing(c, "k", null, 1, "m", null, null, null, null);
        assertThat(attachments.findStuckProcessing(Instant.now().plusSeconds(60), 10)).extracting(ChatAttachment::id).contains(c);
    }

    @Test void accountDeletionRemovesEveryLiveRowOfTheUser() {
        declare(AttachmentKind.FILE);
        declare(AttachmentKind.VOICE);
        assertThat(attachments.deleteAllByUploader(user, Instant.now())).hasSize(2);
        assertThat(attachments.findLiveByUploader(user)).isEmpty();
    }

    @Test void waveformSurvivesTheRoundTrip() {
        UUID id = declare(AttachmentKind.VOICE);
        attachments.markProcessing(id, "k", null, 1, "m", null, null, null, 7300);
        byte[] wf = new byte[64];
        for (int i = 0; i < 64; i++) wf[i] = (byte) (i * 4);
        attachments.markReady(id, "chat/voice/x.m4a", "audio/mp4", 4000, "b".repeat(64), 7300, wf, true, "CLEAN");
        ChatAttachment a = attachments.find(id).orElseThrow();
        assertThat(a.waveform()).containsExactly(wf);
        assertThat(a.noSound()).isTrue();
        assertThat(a.durationMs()).isEqualTo(7300);
        assertThat(AttachmentView.of(a).waveform()).isNotBlank();
    }

    // ── live sessions ───────────────────────────────────────────────────────

    @Test void aLiveSessionEndsExactlyOnceWithOneReason() {
        UUID s = UUID.randomUUID();
        live.insert(s, 5000L, user, conv, false, Instant.now().plusSeconds(3600));
        assertThat(live.activeByUser(user)).hasSize(1);
        assertThat(live.activeInConversation(user, conv)).isPresent();
        assertThat(live.end(s, "STOPPED_BY_USER")).isTrue();
        assertThat(live.end(s, "EXPIRED")).as("the second end loses the race").isFalse();
        LiveLocationStore.Session row = live.find(s).orElseThrow();
        assertThat(row.endReason()).isEqualTo("STOPPED_BY_USER");
        assertThat(row.active()).isFalse();
        assertThat(live.activeByUser(user)).isEmpty();
    }

    @Test void expiryAndExtensionUseTheEndTime() {
        UUID s = UUID.randomUUID();
        live.insert(s, 5001L, user, conv, true, Instant.now().minusSeconds(1));
        assertThat(live.expired(Instant.now(), 10)).extracting(LiveLocationStore.Session::id).contains(s);
        assertThat(live.extend(s, Instant.now().plusSeconds(900))).isTrue();
        assertThat(live.expired(Instant.now(), 10)).extracting(LiveLocationStore.Session::id).doesNotContain(s);
        assertThat(live.find(s).orElseThrow().extendedCount()).isEqualTo(1);
        assertThat(live.find(s).orElseThrow().approximate()).isTrue();
        live.end(s, "EXPIRED");
        assertThat(live.extend(s, Instant.now().plusSeconds(900))).as("cannot extend an ended share").isFalse();
    }

    @Test void aMessageHasAtMostOneSession() {
        live.insert(UUID.randomUUID(), 5002L, user, conv, false, Instant.now().plusSeconds(60));
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.dao.DuplicateKeyException.class,
                () -> live.insert(UUID.randomUUID(), 5002L, user, conv, false, Instant.now().plusSeconds(60)));
    }

    @Test void thereIsNoColumnThatCouldHoldACoordinate() {
        List<String> cols = jdbc.getJdbcTemplate().queryForList(
                "SELECT column_name FROM information_schema.columns WHERE table_name = 'chat_live_location_sessions'", String.class);
        assertThat(cols).noneMatch(c -> c.contains("lat") && !c.equals("last_update_at") || c.contains("lng") || c.contains("lon") || c.contains("coord") || c.contains("position"));
    }

    // ── preferences ─────────────────────────────────────────────────────────

    @Test void preferencesRoundTripAndAMissingRowMeansDefaults() {
        assertThat(prefs.find(user)).isEmpty();
        ChatPreferences p = ChatPreferences.defaults().with("NOBODY", false, false, 2.0, Map.of("video", Map.of("mobile", true)));
        prefs.save(user, p);
        ChatPreferences back = prefs.find(user).orElseThrow();
        assertThat(back.whoCanAddMe()).isEqualTo("NOBODY");
        assertThat(back.blurUnknownMedia()).isFalse();
        assertThat(back.linkPreviews()).isFalse();
        assertThat(back.voiceSpeed()).isEqualTo(2.0);
        assertThat(back.autodownload().get("video")).containsEntry("mobile", true).containsEntry("wifi", true);
        prefs.save(user, back.with("EVERYONE", null, null, null, null));                                      // upsert
        assertThat(prefs.find(user).orElseThrow().whoCanAddMe()).isEqualTo("EVERYONE");
        assertThat(prefs.linkPreviewsOffAmong(List.of(user, other))).containsExactly(user);
    }

    @Test void findByKeyIgnoresDeletedRowsAndPicksTheNewest() {
        UUID id = declare(AttachmentKind.IMAGE);
        attachments.markProcessing(id, "uploads/find-" + id, null, 1, "m", null, null, null, null);
        attachments.markReady(id, "uploads/find-" + id, "m", 1, null, null, null, false, "SKIPPED_IMAGE");
        assertThat(attachments.findByKey(conv, "uploads/find-" + id)).map(ChatAttachment::id).isEqualTo(Optional.of(id));
        assertThat(attachments.findByKeys(List.of("uploads/find-" + id))).hasSize(1);
        attachments.markDeleted(id, Instant.now());
        assertThat(attachments.findByKeys(List.of("uploads/find-" + id))).isEmpty();
    }
}
