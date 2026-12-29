package ak.dev.nibras.app.create.postsettings;

import ak.dev.nibras.app.create.postsettings.PostSettingsService.Settings;
import ak.dev.nibras.app.feed.reels.viewer.ReelDownloadService;
import ak.dev.nibras.app.feed.reels.viewer.ReelMetaStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The creator's per-post choices against the LOCAL database, inside one transaction that is always rolled back (nothing persists).
 * If migration 027 has not been applied to this database yet, the table is created INSIDE the rolled-back transaction from the
 * same SQL, so the test is self-sufficient. Skipped when there is no local database.
 */
class PostSettingsServiceIT {

    DataSourceTransactionManager tm;
    TransactionStatus tx;
    NamedParameterJdbcTemplate jdbc;
    ReelMetaStore reelMeta = mock(ReelMetaStore.class);
    ReelDownloadService downloads = mock(ReelDownloadService.class);
    PostSettingsService service;
    final UUID author = UUID.randomUUID(), post = UUID.randomUUID(), reel = UUID.randomUUID();

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(value);
        return p;
    }

    @BeforeEach
    void open() {
        try {
            DriverManagerDataSource ds = new DriverManagerDataSource(
                    System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/irc"),
                    System.getenv().getOrDefault("DB_USERNAME", "khi"), System.getenv().getOrDefault("DB_PASSWORD", ""));
            ds.getConnection().close();
            tm = new DataSourceTransactionManager(ds);
            jdbc = new NamedParameterJdbcTemplate(ds);
            tx = tm.getTransaction(new DefaultTransactionDefinition());
            jdbc.getJdbcTemplate().execute("""
                    CREATE TABLE IF NOT EXISTS post_settings (
                      post_id uuid PRIMARY KEY, author_id uuid NOT NULL,
                      comments_off boolean NOT NULL DEFAULT false, hide_like_count boolean NOT NULL DEFAULT false,
                      allow_download boolean NOT NULL DEFAULT false,
                      created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now())""");
        } catch (java.sql.SQLException | org.springframework.jdbc.CannotGetJdbcConnectionException e) {
            Assumptions.abort("no local database: " + e.getMessage());
        }
        when(reelMeta.bulk(any())).thenReturn(Map.of());
        service = new PostSettingsService(jdbc, provider(reelMeta), provider(downloads));
    }

    @AfterEach
    void rollback() { if (tx != null) tm.rollback(tx); }

    @Test
    void aPostWithNoRowHasTheDefaults() {
        assertThat(service.get(post)).isEqualTo(Settings.DEFAULT);
        assertThat(service.commentsOff(post)).isFalse();
        assertThat(service.allowDownload(post)).isFalse();
    }

    @Test
    void applyStoresTheChoicesAndALaterPartialApplyChangesOnlyWhatItNames() {
        assertThat(service.apply(post, author, false, true, null, null)).isEqualTo(new Settings(true, false, false));
        assertThat(service.apply(post, author, false, null, true, null)).isEqualTo(new Settings(true, true, false));
        assertThat(service.apply(post, author, false, null, null, true)).isEqualTo(new Settings(true, true, true));
        assertThat(service.apply(post, author, false, false, null, null)).isEqualTo(new Settings(false, true, true));
        assertThat(service.get(post)).isEqualTo(new Settings(false, true, true));
    }

    @Test
    void applyingNothingChangesNothingAndWritesNoRow() {
        service.apply(post, author, false, null, null, null);
        Integer n = jdbc.getJdbcTemplate().queryForObject("SELECT count(*) FROM post_settings WHERE post_id = '" + post + "'", Integer.class);
        assertThat(n).isZero();
    }

    @Test
    void oneBulkLookupAnswersAWholePageAndSkipsPostsWithNoRow() {
        UUID other = UUID.randomUUID();
        service.apply(post, author, false, true, true, false);
        Map<UUID, Settings> bulk = service.bulk(List.of(post, other));
        assertThat(bulk).containsOnlyKeys(post);
        assertThat(bulk.get(post)).isEqualTo(new Settings(true, true, false));
        assertThat(service.bulk(List.of())).isEmpty();
        assertThat(service.bulk(null)).isEmpty();
    }

    @Test
    void aReelsChoicesAreTheUnionOfPostSettingsAndReelMeta() {
        ReelMetaStore.Meta meta = new ReelMetaStore.Meta(reel, author, null, null, null, null, true, "OFF", true, false, List.of(), null, null, null, true, null, null);
        when(reelMeta.bulk(any())).thenReturn(Map.of(reel, meta));
        assertThat(service.get(reel)).isEqualTo(new Settings(true, true, true));        // a choice made through the Reels door holds
        service.apply(reel, author, true, null, null, null);
        assertThat(service.get(reel)).isEqualTo(new Settings(true, true, true));
    }

    @Test
    void aReelsChoicesAreAlsoWrittenToReelMetaSoTheViewerSeesThem() {
        service.apply(reel, author, true, true, true, true);
        verify(reelMeta).updateSettings(eq(reel), eq(author), isNull(), eq(true), eq("OFF"), isNull(), isNull(), eq(true), isNull());
        service.apply(reel, author, true, false, null, null);
        verify(reelMeta).updateSettings(eq(reel), eq(author), isNull(), isNull(), eq("EVERYONE"), isNull(), isNull(), isNull(), isNull());
    }

    @Test
    void aPlainPostNeverTouchesReelMeta() {
        service.apply(post, author, false, true, true, true);
        verify(reelMeta, never()).updateSettings(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void turningDownloadsOffDeletesTheCachedCopiesAtOnce() {
        service.apply(post, author, false, null, null, true);
        verify(downloads, never()).revoke(any());
        service.apply(post, author, false, null, null, false);
        verify(downloads).revoke(post);
    }

    @Test
    void deletingAPostOrAnAccountRemovesTheRowsAndRevokesTheCopies() {
        service.apply(post, author, false, true, null, true);
        service.delete(post);
        assertThat(service.get(post)).isEqualTo(Settings.DEFAULT);
        verify(downloads).revoke(post);

        UUID p2 = UUID.randomUUID(), p3 = UUID.randomUUID();
        service.apply(p2, author, false, true, null, null);
        service.apply(p3, author, false, null, true, null);
        assertThat(service.deleteByAuthor(author)).isEqualTo(2);
        assertThat(service.bulk(List.of(p2, p3))).isEmpty();
    }

    @Test
    void aReelMetaOutageNeverBreaksTheAnswer() {
        when(reelMeta.bulk(any())).thenThrow(new RuntimeException("reel_meta unavailable"));
        service.apply(post, author, false, true, null, null);
        assertThat(service.get(post).commentsOff()).isTrue();
    }

    @Test
    void whenTheReelModuleIsAbsentThePostSettingsAnswerStands() {
        PostSettingsService alone = new PostSettingsService(jdbc, provider(null), provider(null));
        alone.apply(post, author, true, true, null, null);
        assertThat(alone.get(post).commentsOff()).isTrue();
        assertThat(Optional.of(alone).isPresent()).isTrue();
    }
}
