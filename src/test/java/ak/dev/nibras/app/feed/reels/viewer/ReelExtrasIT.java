package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.feed.reels.ReelDtos.*;
import ak.dev.nibras.app.feed.reels.ReelEngineService;
import ak.dev.nibras.app.media.dto.IngestResult;
import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.enums.MediaAssetType;
import ak.dev.nibras.app.media.enums.MediaKind;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.media.service.MediaIngestService;
import ak.dev.nibras.app.media.video.FfmpegArgs;
import ak.dev.nibras.app.media.video.FfprobeParser;
import ak.dev.nibras.app.media.video.ProcessRunner;
import ak.dev.nibras.app.media.video.VideoEngine;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.SaveByUserEntity;
import ak.dev.nibras.app.post.cassandra.entity.SaveLookupEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.repository.SaveLookupRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraNotificationService;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.post.cassandra.service.CassandraSaveService;
import ak.dev.nibras.app.research.service.S3StorageService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.cassandra.core.cql.CqlOperations;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The v2 extras' SQL and jobs against the LOCAL development database, inside ONE transaction that is always rolled
 * back (migration 023's DDL is applied inside it when the database doesn't have it yet). Downloads and remixes run real
 * ffmpeg on synthetic clips against an in-memory storage. Skipped without a database (and the ffmpeg parts without
 * ffmpeg). Run on demand: {@code -Dtest=ReelExtrasIT}.
 */
@SuppressWarnings("unchecked")
class ReelExtrasIT {

    DataSourceTransactionManager tm;
    TransactionStatus tx;
    NamedParameterJdbcTemplate jdbc;
    ReelMetaStore meta;
    final UUID reel = UUID.randomUUID(), author = UUID.randomUUID(), fan = UUID.randomUUID(), asset = UUID.randomUUID();

    @BeforeEach
    void open() throws Exception {
        SingleConnectionDataSource ds = new SingleConnectionDataSource(
                System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/irc"),
                System.getenv().getOrDefault("DB_USERNAME", "khi"), System.getenv().getOrDefault("DB_PASSWORD", ""), true);
        try { ds.getConnection().isValid(2); } catch (Exception e) { Assumptions.abort("no local database"); }
        tm = new DataSourceTransactionManager(ds);
        jdbc = new NamedParameterJdbcTemplate(ds);
        tx = tm.getTransaction(new DefaultTransactionDefinition());
        Integer n = jdbc.getJdbcTemplate().queryForObject(
                "SELECT count(*) FROM information_schema.tables WHERE table_name = 'reel_remixes'", Integer.class);
        if (n == null || n == 0) {
            String yaml = Files.readString(Path.of("src/main/resources/db/changelog/changes/023-reels-extras.yaml"));
            for (String block : yaml.split("sql: \\|")) {
                int end = block.indexOf("rollback:");
                if (end < 0 || !(block.contains("CREATE") || block.contains("ALTER"))) continue;
                String sql = block.substring(0, end).replaceAll("(?m)^\\s*-?\\s*$", "");
                for (String stmt : sql.split(";")) if (!stmt.isBlank()) jdbc.getJdbcTemplate().execute(stmt.strip());
            }
        }
        meta = new ReelMetaStore(jdbc);
    }

    @AfterEach
    void close() { if (tx != null) tm.rollback(tx); }

    static <T> ObjectProvider<T> provider(T v) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(v);
        return p;
    }

    /** Runs submitted jobs on the calling thread. */
    static final class Inline extends AbstractExecutorService {
        boolean down;
        @Override public void execute(Runnable r) { r.run(); }
        @Override public void shutdown() { down = true; }
        @Override public List<Runnable> shutdownNow() { down = true; return List.of(); }
        @Override public boolean isShutdown() { return down; }
        @Override public boolean isTerminated() { return down; }
        @Override public boolean awaitTermination(long t, TimeUnit u) { return true; }
    }

    /** In-memory storage. */
    static final class MemStorage implements S3StorageService {
        final Map<String, byte[]> objects = new HashMap<>();
        @Override public String upload(MultipartFile file, String prefix) { throw new UnsupportedOperationException(); }
        @Override public void delete(String key) { objects.remove(key); }
        @Override public String getPublicUrl(String key) { return "https://cdn/" + key; }
        @Override public String getPreSignedUrl(String key, int m) { return "https://signed/" + key + "?exp=" + m; }
        @Override public S3ObjectStream getObject(String key) {
            byte[] b = objects.get(key);
            if (b == null) throw new IllegalStateException("missing " + key);
            return new S3ObjectStream(new ByteArrayInputStream(b), "video/mp4", b.length);
        }
        @Override public String putFile(Path file, String key, String ct) {
            try { objects.put(key, Files.readAllBytes(file)); } catch (Exception e) { throw new RuntimeException(e); }
            return key;
        }
    }

    static String bin(String name) {
        for (String d : List.of("/opt/homebrew/bin/", "/usr/local/bin/", "/usr/bin/")) if (Files.isExecutable(Path.of(d + name))) return d + name;
        return null;
    }

    static byte[] clip(Path dir, String src, double s, boolean audio) throws Exception {
        String ff = bin("ffmpeg");
        Assumptions.assumeTrue(ff != null && bin("ffprobe") != null, "ffmpeg not installed");
        Path out = dir.resolve(UUID.randomUUID() + ".mp4");
        List<String> c = new ArrayList<>(List.of(ff, "-hide_banner", "-nostdin", "-y", "-loglevel", "error", "-f", "lavfi", "-i", src + ":d=" + s));
        if (audio) c.addAll(List.of("-f", "lavfi", "-i", "sine=frequency=330:d=" + s));
        c.addAll(List.of("-c:v", "libx264", "-pix_fmt", "yuv420p", "-preset", "ultrafast"));
        if (audio) c.addAll(List.of("-c:a", "aac", "-shortest"));
        c.add(out.toString());
        assertThat(ProcessRunner.run(c, dir, 60, null).ok()).isTrue();
        return Files.readAllBytes(out);
    }

    VideoEngine engineWithRealFfmpeg() {
        VideoEngine ve = mock(VideoEngine.class);
        when(ve.ffmpeg()).thenReturn(bin("ffmpeg"));
        when(ve.probe(any())).thenAnswer(i -> {
            Path f = i.getArgument(0);
            ProcessRunner.Result r = ProcessRunner.run(FfmpegArgs.probe(bin("ffprobe"), f), f.getParent(), 30, null);
            return FfprobeParser.parse(new ObjectMapper().readTree(r.output()), Files.size(f));
        });
        return ve;
    }

    ReelEngineService visibleEngine() {
        ReelEngineService e = mock(ReelEngineService.class);
        ReelCard c = new ReelCard(reel, new Creator(author, "A", null, false), new Video(null, null, 0, null),
                List.of(), null, "t", new Counts(0, 0, 0), false, false, null, List.of(), Instant.now());
        when(e.single(any(), eq(reel))).thenReturn(Optional.of(c));
        return e;
    }

    PostByIdRepository postsWithReel() {
        PostByIdRepository r = mock(PostByIdRepository.class);
        PostByIdEntity p = new PostByIdEntity();
        p.setId(reel); p.setAuthorId(author); p.setPostType("REEL"); p.setStatus("PUBLISHED");
        p.setMediaIds(List.of(asset.toString())); p.setMediaTypes(List.of("VIDEO"));
        when(r.findById(reel)).thenReturn(Optional.of(p));
        return r;
    }

    // ── creator defaults, remix attribution, sound backfill ──────────────

    @Test
    void creatorDefaultsAreCopiedOntoNewReelsOnly() {
        meta.ensure(reel, author);
        assertThat(meta.one(reel).orElseThrow().downloadAllowed()).isFalse();
        meta.saveCreatorSettings(author, true, true);
        UUID later = UUID.randomUUID();
        meta.markPublished(later, author, Instant.now());
        assertThat(meta.one(later).orElseThrow().downloadAllowed()).isTrue();
        assertThat(meta.one(later).orElseThrow().remixAllowed()).isTrue();
        assertThat(meta.one(reel).orElseThrow().downloadAllowed()).isFalse();          // existing reel keeps its own
        assertThat(meta.saveCreatorSettings(author, null, false)).isEqualTo(new ReelMetaStore.CreatorSettings(true, false));
    }

    @Test
    void remixAttributionAndSoundBackfillNeverOverwrite() {
        UUID src = UUID.randomUUID(), sound = UUID.randomUUID(), other = UUID.randomUUID();
        meta.setRemixOf(reel, author, src, fan);
        assertThat(meta.one(reel).orElseThrow().remixOfReelId()).isEqualTo(src);
        assertThat(meta.recordSoundIfMissing(reel, author, sound)).isTrue();
        assertThat(meta.recordSoundIfMissing(reel, author, other)).isFalse();
        assertThat(meta.one(reel).orElseThrow().soundId()).isEqualTo(sound);
    }

    // ── collections ──────────────────────────────────────────────────────

    @Test
    void collectionsRegistryCountsRenameAndDelete() {
        CassandraSaveService saves = mock(CassandraSaveService.class);
        SaveLookupRepository lookup = mock(SaveLookupRepository.class);
        CqlOperations cql = mock(CqlOperations.class);
        Instant t1 = Instant.parse("2026-12-01T10:00:00Z"), t2 = Instant.parse("2026-12-02T10:00:00Z");
        UUID p1 = UUID.randomUUID(), p2 = UUID.randomUUID();
        when(saves.savesForUser(eq(fan), anyInt())).thenReturn(List.of(
                SaveByUserEntity.builder().userId(fan).createdAt(t2).postId(p2).collectionName("recipes").build(),
                SaveByUserEntity.builder().userId(fan).createdAt(t1).postId(p1).collectionName(null).build()));
        SaveCollectionService svc = new SaveCollectionService(jdbc, saves, lookup, cql);

        svc.create(fan, "Recipes");
        assertThatThrownBy(() -> svc.create(fan, "RECIPES")).hasFieldOrPropertyWithValue("errorCode", "COLLECTION_EXISTS");
        svc.create(fan, "Empty one");
        var list = svc.list(fan);
        assertThat(list.get(0).name()).isNull();
        assertThat(list.get(0).count()).isEqualTo(2);
        assertThat(list).anySatisfy(c -> { assertThat(c.name()).isEqualTo("Recipes"); assertThat(c.count()).isEqualTo(1); });
        assertThat(list).anySatisfy(c -> { assertThat(c.name()).isEqualTo("Empty one"); assertThat(c.count()).isZero(); });

        svc.rename(fan, "recipes", "Food");
        verify(cql).execute(startsWith("UPDATE saves_by_post_user SET collection_name"), eq("Food"), eq(p2), eq(fan));
        verify(cql).execute(startsWith("UPDATE saves_by_user SET collection_name"), eq("Food"), eq(fan), eq(t2), eq(p2));
        assertThat(svc.list(fan)).extracting(SaveCollectionService.CollectionInfo::name).contains("Food").doesNotContain("Recipes");

        when(lookup.find(p1, fan)).thenReturn(Optional.of(SaveLookupEntity.builder().postId(p1).userId(fan).createdAt(t1).build()));
        svc.move(fan, p1, "Food");
        verify(cql).execute(startsWith("UPDATE saves_by_user SET collection_name"), eq("Food"), eq(fan), eq(t1), eq(p1));
        when(lookup.find(p2, UUID.randomUUID())).thenReturn(Optional.empty());
        assertThatThrownBy(() -> svc.move(fan, UUID.randomUUID(), "Food")).hasFieldOrPropertyWithValue("errorCode", "NOT_SAVED");

        svc.delete(fan, "Empty one", false);
        assertThat(svc.list(fan)).extracting(SaveCollectionService.CollectionInfo::name).doesNotContain("Empty one");
        svc.erase(fan);
        assertThat(jdbc.getJdbcTemplate().queryForObject("SELECT count(*) FROM save_collections WHERE user_id = '" + fan + "'", Integer.class)).isZero();
    }

    // ── downloads (real ffmpeg) ──────────────────────────────────────────

    ReelDownloadService downloads(MemStorage s3, ReelMediaSource source) {
        ReelDownloadService d = new ReelDownloadService(visibleEngine(), postsWithReel(), meta, source,
                provider(engineWithRealFfmpeg()), provider(s3), mock(RateLimiter.class), jdbc, provider(null));
        d.useExecutor(new Inline());
        return d;
    }

    @Test
    void downloadsNeedTheCreatorsPermissionThenServeASignedWatermarkedCopyAndRevokeCleansUp(@TempDir Path dir) throws Exception {
        MemStorage s3 = new MemStorage();
        s3.objects.put("videos/x/v1/mp4/720.mp4", clip(dir, "testsrc2=s=720x1280:r=30", 2, true));
        ReelMediaSource source = mock(ReelMediaSource.class);
        when(source.bestKey(asset)).thenReturn(Optional.of("videos/x/v1/mp4/720.mp4"));
        when(source.fetch(anyString(), any(), anyString())).thenAnswer(i -> {
            Path out = ((Path) i.getArgument(1)).resolve((String) i.getArgument(2));
            Files.write(out, s3.objects.get((String) i.getArgument(0)));
            return out;
        });
        meta.ensure(reel, author);
        ReelDownloadService d = downloads(s3, source);

        assertThatThrownBy(() -> d.request(fan, reel)).hasFieldOrPropertyWithValue("errorCode", "DOWNLOAD_DISABLED");
        meta.updateSettings(reel, author, null, null, null, null, null, true, null);

        ReelDownloadService.Status first = d.request(fan, reel);            // the inline executor builds it right away
        assertThat(first.status()).isEqualTo("PENDING");
        ReelDownloadService.Status ready = d.status(fan, reel);
        assertThat(ready.status()).isEqualTo("READY");
        assertThat(ready.url()).startsWith("https://signed/downloads/reels/" + reel + "/");
        assertThat(ready.expiresAt()).isAfter(Instant.now());
        String key = s3.objects.keySet().stream().filter(k -> k.startsWith("downloads/")).findFirst().orElseThrow();
        assertThat(s3.objects.get(key).length).isGreaterThan(1000).isLessThan((int) ReelDownloadService.MAX_BYTES);
        assertThat(d.request(fan, reel).status()).isEqualTo("READY");      // cached: no second build

        d.revoke(reel);
        assertThat(s3.objects).doesNotContainKey(key);
        assertThat(d.status(author, reel).status()).isEqualTo("NONE");
    }

    @Test
    void theCreatorMayAlwaysDownloadTheirOwnReel(@TempDir Path dir) throws Exception {
        MemStorage s3 = new MemStorage();
        s3.objects.put("k.mp4", clip(dir, "testsrc=s=480x854:r=30", 1, false));
        ReelMediaSource source = mock(ReelMediaSource.class);
        when(source.bestKey(asset)).thenReturn(Optional.of("k.mp4"));
        when(source.fetch(anyString(), any(), anyString())).thenAnswer(i -> {
            Path out = ((Path) i.getArgument(1)).resolve((String) i.getArgument(2));
            Files.write(out, s3.objects.get("k.mp4"));
            return out;
        });
        meta.ensure(reel, author);
        ReelDownloadService d = downloads(s3, source);
        d.request(author, reel);
        assertThat(d.status(author, reel).status()).isEqualTo("READY");
    }

    // ── remix (real ffmpeg) ──────────────────────────────────────────────

    @Test
    void remixComposesANewReelOfTheRemixerWithAttributionAndNotifiesTheCreator(@TempDir Path dir) throws Exception {
        MemStorage s3 = new MemStorage();
        UUID clipAsset = UUID.randomUUID(), newReel = UUID.randomUUID();
        s3.objects.put("orig.mp4", clip(dir, "testsrc2=s=720x1280:r=30", 3, true));
        s3.objects.put("clip.mp4", clip(dir, "testsrc=s=720x1280:r=30", 2, true));
        ReelMediaSource source = mock(ReelMediaSource.class);
        when(source.bestKey(asset)).thenReturn(Optional.of("orig.mp4"));
        when(source.bestKey(clipAsset)).thenReturn(Optional.of("clip.mp4"));
        when(source.fetch(anyString(), any(), anyString())).thenAnswer(i -> {
            Path out = ((Path) i.getArgument(1)).resolve((String) i.getArgument(2));
            Files.write(out, s3.objects.get((String) i.getArgument(0)));
            return out;
        });
        MediaAssetRepository assets = mock(MediaAssetRepository.class);
        MediaAsset clipRow = new MediaAsset();
        clipRow.setId(clipAsset); clipRow.setOwnerId(fan); clipRow.setType(MediaAssetType.VIDEO);
        when(assets.findById(clipAsset)).thenReturn(Optional.of(clipRow));
        MediaIngestService ingest = mock(MediaIngestService.class);
        List<Long> ingestedBytes = new ArrayList<>();
        when(ingest.ingest(any(), any(), eq(fan), anyString())).thenAnswer(i -> {
            MultipartFile f = i.getArgument(0);
            ingestedBytes.add(f.getSize());
            return new IngestResult(UUID.randomUUID(), MediaKind.VIDEO, "https://cdn/remix.mp4", "https://cdn/p.jpg", "k",
                    Map.of(), 1080, 960, 2, f.getSize(), "video/mp4", "remix.mp4", true);
        });
        CassandraPostService posts = mock(CassandraPostService.class);
        PostByIdEntity created = new PostByIdEntity();
        created.setId(newReel);
        when(posts.createPost(any())).thenReturn(created);
        CassandraNotificationService notes = mock(CassandraNotificationService.class);

        ReelRemixService svc = new ReelRemixService(visibleEngine(), postsWithReel(), meta, source, provider(engineWithRealFfmpeg()),
                provider(assets), provider(ingest), provider(posts), provider(notes), mock(RateLimiter.class), jdbc);
        svc.useExecutor(new Inline());

        meta.ensure(reel, author);
        assertThatThrownBy(() -> svc.request(fan, reel, new ReelRemixService.RemixRequest(clipAsset, "BOTH", "mine")))
                .hasFieldOrPropertyWithValue("errorCode", "REMIX_DISABLED");
        meta.updateSettings(reel, author, null, null, null, null, true, null, null);
        assertThatThrownBy(() -> svc.request(author, reel, new ReelRemixService.RemixRequest(clipAsset, "BOTH", null)))
                .hasFieldOrPropertyWithValue("errorCode", "REMIX_SOURCE_INVALID");          // not the author's clip
        assertThatThrownBy(() -> svc.request(fan, reel, new ReelRemixService.RemixRequest(clipAsset, "LOUD", null)))
                .hasFieldOrPropertyWithValue("errorCode", "REMIX_SOURCE_INVALID");

        ReelRemixService.Status s = svc.request(fan, reel, new ReelRemixService.RemixRequest(clipAsset, "BOTH", "with @a"));
        ReelRemixService.Status done = svc.status(fan, s.remixId());
        assertThat(done.status()).as(String.valueOf(done.error())).isEqualTo("READY");
        assertThat(done.reelId()).isEqualTo(newReel);
        assertThat(ingestedBytes).hasSize(1).allSatisfy(b -> assertThat(b).isGreaterThan(1000));
        verify(posts).createPost(argThat(cmd -> "REEL".equals(cmd.postType()) && fan.equals(cmd.authorId())
                && "with @a".equals(cmd.textContent())));
        assertThat(meta.one(newReel).orElseThrow().remixOfReelId()).isEqualTo(reel);
        assertThat(meta.one(newReel).orElseThrow().remixOfAuthorId()).isEqualTo(author);
        verify(notes).deliverAsync(argThat((CassandraNotificationService.DeliverRequest r) -> author.equals(r.userId())));
        assertThatThrownBy(() -> svc.status(author, s.remixId())).hasFieldOrPropertyWithValue("errorCode", "REMIX_NOT_FOUND");
    }

    // ── erasure ──────────────────────────────────────────────────────────

    @Test
    void erasureRemovesTheUsersExtrasRows() {
        SaveCollectionService sc = new SaveCollectionService(jdbc, mock(CassandraSaveService.class), mock(SaveLookupRepository.class), mock(CqlOperations.class));
        sc.create(fan, "Mine");
        meta.saveCreatorSettings(fan, true, true);
        new ReelViewerErasureStep(jdbc).run(fan);
        assertThat(jdbc.getJdbcTemplate().queryForObject("SELECT count(*) FROM save_collections WHERE user_id = '" + fan + "'", Integer.class)).isZero();
        assertThat(meta.creatorSettings(fan)).isEqualTo(ReelMetaStore.CreatorSettings.defaults());
    }
}
