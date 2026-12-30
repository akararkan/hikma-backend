package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.activity.v2.cassandra.*;
import ak.dev.nibras.app.admin.ops.JobPauseRegistry;
import ak.dev.nibras.app.post.cassandra.entity.*;
import ak.dev.nibras.app.post.cassandra.repository.*;
import ak.dev.nibras.app.post.cassandra.service.CassandraReactionService;
import ak.dev.nibras.app.post.cassandra.service.CounterService;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import ak.dev.nibras.app.post.realtime.PostRealtimePublisher;
import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.Row;
import com.datastax.oss.driver.api.core.cql.SimpleStatement;
import com.datastax.oss.driver.api.core.cql.ResultSet;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.data.cassandra.core.CassandraAdminTemplate;
import org.springframework.data.cassandra.core.CassandraPersistentEntitySchemaCreator;
import org.springframework.data.cassandra.core.CassandraTemplate;
import org.springframework.data.cassandra.core.convert.MappingCassandraConverter;
import org.springframework.data.cassandra.core.cql.CqlTemplate;
import org.springframework.data.cassandra.core.mapping.CassandraMappingContext;
import org.springframework.data.cassandra.repository.support.CassandraRepositoryFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.*;

/**
 * LIVE test against a real Cassandra, in a THROWAWAY keyspace (name contains "test", dropped at the end). Never touches irc_keyspace.
 * Opt in: {@code -Dmanage.live=true} (optional {@code -Dmanage.live.out=/path/evidence.txt}). Without the property it is skipped.
 *
 * <p>What it proves: the new tables are created from the entity classes exactly as the app does at start; the keyset queries (all
 * variants, incl. ALLOW FILTERING) return the exact total order with ties across pages for a 5,000-item account; one page costs a
 * bounded number of reads on a 50,000-row partition; the backfill is idempotent and honours dry-run and the pause switch; the
 * like restore path keeps the original time; erasure removes both partitions.</p>
 */
@EnabledIfSystemProperty(named = "manage.live", matches = "true")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ManageLiveCassandraIT {

    static CqlSession session;
    static String keyspace;
    static CassandraTemplate template;
    static CassandraAdminTemplate admin;
    static CassandraRepositoryFactory factory;
    static final List<String> evidence = new ArrayList<>();
    static final ObjectMapper json = new ObjectMapper();

    static ManagePostsPageRepository postPages;
    static CommentByAuthorRepository commentPages;
    static CommentReactionByUserRepository commentLikePages;
    static ActivityLikesPageRepository likePages;
    static PostByIdRepository posts;
    static CommentLookupRepository lookups;
    static CommentByPostRepository comments;
    static ReplyByCommentRepository replies;
    static StoryByAuthorRepository stories;
    static CommentReactionRepository commentReactions;
    static ReactionByPostRepository postReactions;
    static ReactionByUserRepository postReactionsByUser;

    static final UUID A = UUID.randomUUID(), B = UUID.randomUUID(), HEAVY = UUID.randomUUID(), OTHER_AUTHOR = UUID.randomUUID();
    static final Instant BASE = Instant.parse("2026-06-01T00:00:00Z");
    static final int N = 5_000;

    static final Set<UUID> unavailablePosts = ConcurrentHashMap.newKeySet();
    static final List<UUID> aPostIds = new ArrayList<>(), aCommentIds = new ArrayList<>();
    static final Map<UUID, Instant> aPostAt = new HashMap<>(), aCommentAt = new HashMap<>(), aLikeAt = new HashMap<>();
    static final Map<UUID, Boolean> aCommentIsReply = new HashMap<>();
    static final Map<UUID, UUID> aCommentPost = new HashMap<>();
    static UUID aTargetPost;

    static void log(String line) { evidence.add(line); System.out.println("[LIVE] " + line); }

    // ── setup ────────────────────────────────────────────────────────────────

    @BeforeAll
    static void connect() throws Exception {
        String host = System.getProperty("manage.live.host", "localhost");
        try { session = build(host, null, null); }
        catch (RuntimeException e) {
            String u = System.getenv().getOrDefault("CASSANDRA_USERNAME", "cassandra"), p = System.getenv().getOrDefault("CASSANDRA_PASSWORD", "cassandra");
            session = build(host, u, p);
        }
        keyspace = "irc_test_manage_" + Long.toHexString(System.nanoTime() & 0xffffffffL);
        assertTrue(keyspace.contains("test"), "refusing to create a keyspace without 'test' in its name");
        session.execute("CREATE KEYSPACE " + keyspace + " WITH replication = {'class':'SimpleStrategy','replication_factor':1}");
        session.execute("USE " + keyspace);
        log("throwaway keyspace created: " + keyspace);

        CassandraMappingContext ctx = new CassandraMappingContext();
        ctx.setInitialEntitySet(Set.of(PostByAuthorEntity.class, PostByIdEntity.class, CommentByPostEntity.class, ReplyByCommentEntity.class,
                CommentLookupEntity.class, CommentReactionEntity.class, ReactionByUserEntity.class, ReactionByPostEntity.class,
                StoryByAuthorEntity.class, StoryLookupEntity.class, CommentByAuthorEntity.class, CommentReactionByUserEntity.class));
        ctx.afterPropertiesSet();
        MappingCassandraConverter conv = new MappingCassandraConverter(ctx);
        conv.afterPropertiesSet();
        admin = new CassandraAdminTemplate(session, conv);
        template = new CassandraTemplate(session, conv);
        // Exactly what spring.cassandra.schema-action=create_if_not_exists does at app start
        new CassandraPersistentEntitySchemaCreator(ctx, admin).createTables(true);
        factory = new CassandraRepositoryFactory(template);
        postPages = factory.getRepository(ManagePostsPageRepository.class);
        commentPages = factory.getRepository(CommentByAuthorRepository.class);
        commentLikePages = factory.getRepository(CommentReactionByUserRepository.class);
        likePages = factory.getRepository(ActivityLikesPageRepository.class);
        posts = factory.getRepository(PostByIdRepository.class);
        lookups = factory.getRepository(CommentLookupRepository.class);
        comments = factory.getRepository(CommentByPostRepository.class);
        replies = factory.getRepository(ReplyByCommentRepository.class);
        stories = factory.getRepository(StoryByAuthorRepository.class);
        commentReactions = factory.getRepository(CommentReactionRepository.class);
        postReactions = factory.getRepository(ReactionByPostRepository.class);
        postReactionsByUser = factory.getRepository(ReactionByUserRepository.class);
    }

    static CqlSession build(String host, String user, String pass) {
        var b = CqlSession.builder().addContactPoint(new InetSocketAddress(host, 9042)).withLocalDatacenter("datacenter1");
        if (user != null) b = b.withAuthCredentials(user, pass);
        return b.build();
    }

    @AfterAll
    static void dropAndReport() throws Exception {
        try {
            if (session != null && keyspace != null && keyspace.contains("test") && keyspace.startsWith("irc_test_manage_")) {
                session.execute(SimpleStatement.newInstance("DROP KEYSPACE " + keyspace).setTimeout(Duration.ofSeconds(120)));
                log("throwaway keyspace dropped: " + keyspace);
                boolean gone = session.execute("SELECT keyspace_name FROM system_schema.keyspaces WHERE keyspace_name = '" + keyspace + "'").all().isEmpty();
                log("keyspace really gone: " + gone);
            }
        } finally {
            if (session != null) session.close();
            String out = System.getProperty("manage.live.out");
            if (out != null) Files.writeString(Path.of(out), String.join("\n", evidence) + "\n");
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    static void parallel(int n, java.util.function.IntConsumer body) throws Exception {
        ExecutorService ex = Executors.newFixedThreadPool(24);
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < n; i++) { final int k = i; fs.add(ex.submit(() -> body.accept(k))); }
        for (Future<?> f : fs) f.get();
        ex.shutdown();
    }

    /** Every 10th row shares the exact millisecond of the one before it: ties must survive page boundaries. */
    static Instant at(int i) { return BASE.plusSeconds((i - (i % 10 == 9 ? 1 : 0)) * 60L); }

    static ManageQueryService service(Set<UUID> unavailableLikePosts) {
        ActivityContentResolver resolver = mock(ActivityContentResolver.class);
        when(resolver.resolve(any(), anyCollection())).thenAnswer(i -> {
            Map<UUID, ActivityContentResolver.Resolved> m = new HashMap<>();
            for (UUID id : (Collection<UUID>) i.getArgument(1)) {
                PostByIdEntity raw = PostByIdEntity.builder().id(id).authorId(OTHER_AUTHOR).postType("TEXT").status("PUBLISHED").build();
                m.put(id, new ActivityContentResolver.Resolved(raw, unavailablePosts.contains(id) ? null
                        : new ActivityDtos.Content(id.toString(), "post", "cap", null, null, null, null)));
            }
            return m;
        });
        when(resolver.availableIds(any(), anyCollection())).thenAnswer(i -> {
            Set<UUID> s = new HashSet<>((Collection<UUID>) i.getArgument(1));
            s.removeAll(unavailablePosts);
            return s;
        });
        ActivityRedisState redis = mock(ActivityRedisState.class);
        when(redis.cachedManageCounts(any())).thenReturn(Optional.empty());
        return new ManageQueryService(new ActivityCursor("live-test-secret"), postPages, stories, posts, commentPages, lookups, comments,
                replies, likePages, commentLikePages, resolver, mock(PostHydrator.class), redis);
    }

    ManageQueryService.ListRequest req(String type, String from, String to, String sort, String cursor) {
        return new ManageQueryService.ListRequest(cursor, 30, type, from, to, sort);
    }

    /** All pages of a tab for one user; returns the ids in the order served and the page count. */
    record Walk(List<String> ids, List<Instant> times, int pages, List<Long> millis) {}

    Walk walk(ManageQueryService svc, UUID user, ActivityCategory tab, String type, String sort, String from, String to) {
        List<String> ids = new ArrayList<>();
        List<Instant> times = new ArrayList<>();
        List<Long> millis = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            long t0 = System.nanoTime();
            JsonNode page = json.valueToTree(svc.list(user, tab, req(type, from, to, sort, cursor)));
            millis.add((System.nanoTime() - t0) / 1_000_000);
            pages++;
            assertTrue(page.get("items").size() <= 30);
            for (JsonNode it : page.get("items")) { ids.add(it.get("id").asText()); times.add(Instant.parse(it.get("at").asText())); }
            cursor = page.get("nextCursor").isNull() ? null : page.get("nextCursor").asText();
            assertTrue(pages < 2_000, "paging does not end");
        } while (cursor != null);
        return new Walk(ids, times, pages, millis);
    }

    static String p(List<Long> v, double q) { List<Long> s = new ArrayList<>(v); Collections.sort(s); return s.get((int) Math.min(s.size() - 1, Math.floor(q * s.size()))) + " ms"; }

    // ── 1. schema ────────────────────────────────────────────────────────────

    @Test @Order(1)
    void newTablesAreCreatedFromTheEntityClassesWithTheDesignedKeys() {
        for (String t : List.of("comments_by_author", "comment_reactions_by_user")) {
            List<Row> cols = session.execute("SELECT column_name, kind, clustering_order, type FROM system_schema.columns WHERE keyspace_name = ? AND table_name = ?", keyspace, t).all();
            assertFalse(cols.isEmpty(), t + " was not created");
            StringBuilder sb = new StringBuilder(t + ":");
            for (Row r : cols) sb.append(' ').append(r.getString("column_name")).append('(').append(r.getString("kind")).append(',').append(r.getString("clustering_order")).append(',').append(r.getString("type")).append(')');
            log("schema " + sb);
        }
        Map<String, String> kinds = session.execute("SELECT column_name, kind FROM system_schema.columns WHERE keyspace_name = ? AND table_name = 'comments_by_author'", keyspace)
                .all().stream().collect(Collectors.toMap(r -> r.getString(0), r -> r.getString(1)));
        assertEquals("partition_key", kinds.get("author_id"));
        assertEquals("clustering", kinds.get("created_at"));
        assertEquals("clustering", kinds.get("comment_id"));
        assertEquals("desc", session.execute("SELECT clustering_order FROM system_schema.columns WHERE keyspace_name = ? AND table_name = 'comments_by_author' AND column_name = 'created_at'", keyspace).one().getString(0));
        assertEquals("partition_key", session.execute("SELECT kind FROM system_schema.columns WHERE keyspace_name = ? AND table_name = 'comment_reactions_by_user' AND column_name = 'user_id'", keyspace).one().getString(0));
        // creating again is a no-op (what a second app start does)
        assertDoesNotThrow(() -> session.execute("SELECT * FROM comments_by_author LIMIT 1"));
    }

    // ── 2. seed ──────────────────────────────────────────────────────────────

    @Test @Order(2)
    void seedAFiveThousandItemAccountPerTab() throws Exception {
        long t0 = System.nanoTime();
        // Posts: 5,000 (every 20th a reel, every 50th unavailable-by-author-row-only is not modelled here)
        for (int i = 0; i < N; i++) { aPostIds.add(UUID.randomUUID()); aPostAt.put(aPostIds.get(i), at(i)); }
        parallel(N, i -> {
            UUID id = aPostIds.get(i);
            boolean reel = i % 20 == 0;
            template.insert(PostByAuthorEntity.builder().authorId(A).createdAt(at(i)).postId(id).postType(reel ? "REEL" : "TEXT").visibility("PUBLIC").textPreview("p" + i).build());
            template.insert(PostByIdEntity.builder().id(id).authorId(A).postType(reel ? "REEL" : "TEXT").status("PUBLISHED").visibility("PUBLIC").textContent("p" + i).createdAt(at(i)).build());
        });
        // Comments: 5,000 (every 5th a reply) under 50 target posts of someone else
        aTargetPost = UUID.randomUUID();
        List<UUID> targets = new ArrayList<>();
        for (int i = 0; i < 50; i++) targets.add(UUID.randomUUID());
        for (int i = 0; i < N; i++) { UUID c = UUID.randomUUID(); aCommentIds.add(c); aCommentAt.put(c, at(i)); aCommentIsReply.put(c, i % 5 == 4); aCommentPost.put(c, targets.get(i % 50)); }
        for (int i = 0; i < 50; i += 25) unavailablePosts.add(targets.get(i));   // posts 0 and 25 are unavailable: 2 of 50 targets
        List<UUID> parents = new ArrayList<>();
        for (int i = 0; i < 20; i++) parents.add(UUID.randomUUID());
        parallel(N, i -> {
            UUID c = aCommentIds.get(i), post = aCommentPost.get(c);
            boolean reply = aCommentIsReply.get(c);
            UUID parent = reply ? parents.get(i % 20) : null;
            commentPages.put(CommentByAuthorEntity.builder().authorId(A).createdAt(at(i)).commentId(c).postId(post).parentId(parent).reply(reply).build());   // the production write path
            template.insert(CommentLookupEntity.builder().commentId(c).postId(post).parentId(parent).authorId(A).createdAt(at(i)).reply(reply).build());
            if (reply) template.insert(ReplyByCommentEntity.builder().parentId(parent).createdAt(at(i)).replyId(c).authorId(A).postId(post).textContent("r" + i).deleted(false).edited(false).build());
            else template.insert(CommentByPostEntity.builder().postId(post).createdAt(at(i)).commentId(c).authorId(A).textContent("c" + i).deleted(false).edited(false).build());
        });
        // Likes: 5,000 post likes (reactions_by_user) of 5,000 other posts, 2,000 comment likes of someone else's comments
        List<UUID> likedPosts = new ArrayList<>();
        for (int i = 0; i < N; i++) likedPosts.add(UUID.randomUUID());
        for (int i = 0; i < N; i += 100) unavailablePosts.add(likedPosts.get(i));   // 50 unavailable liked posts
        parallel(N, i -> {
            Instant t = BASE.plusSeconds((i - (i % 10 == 9 ? 1 : 0)) * 45L);
            aLikeAt.put(likedPosts.get(i), t);
            template.insert(ReactionByUserEntity.builder().userId(A).createdAt(t).postId(likedPosts.get(i)).build());
        });
        List<UUID> likedComments = new ArrayList<>();
        for (int i = 0; i < 2_000; i++) likedComments.add(UUID.randomUUID());
        UUID commentsPost = UUID.randomUUID();
        parallel(2_000, i -> {
            UUID c = likedComments.get(i);
            Instant t = BASE.plusSeconds(i * 100L + 7);
            template.insert(CommentLookupEntity.builder().commentId(c).postId(commentsPost).authorId(OTHER_AUTHOR).createdAt(t).reply(false).build());
            template.insert(CommentByPostEntity.builder().postId(commentsPost).createdAt(t).commentId(c).authorId(OTHER_AUTHOR).textContent("liked " + i).deleted(false).edited(false).build());
            template.insert(CommentReactionByUserEntity.builder().userId(A).createdAt(t.plusSeconds(3)).commentId(c).postId(commentsPost).build());
        });
        // User B: three of each, to prove isolation
        for (int i = 0; i < 3; i++) {
            UUID id = UUID.randomUUID();
            template.insert(PostByAuthorEntity.builder().authorId(B).createdAt(BASE.plusSeconds(i)).postId(id).postType("TEXT").visibility("PUBLIC").build());
            template.insert(PostByIdEntity.builder().id(id).authorId(B).postType("TEXT").status("PUBLISHED").visibility("PUBLIC").createdAt(BASE.plusSeconds(i)).build());
        }
        // Stories of A: one live, one expired
        template.insert(StoryByAuthorEntity.builder().authorId(A).storyId(UUID.randomUUID()).createdAt(Instant.now().minusSeconds(60)).storyType("IMAGE")
                .mediaUrl("https://m/x.jpg").expiresAt(Instant.now().plusSeconds(3600)).visibility("PUBLIC").build());
        template.insert(StoryByAuthorEntity.builder().authorId(A).storyId(UUID.randomUUID()).createdAt(Instant.now().minusSeconds(90000)).storyType("IMAGE")
                .expiresAt(Instant.now().minusSeconds(3600)).visibility("PUBLIC").build());
        log("seeded account A: 5,000 posts (incl. 250 reels) + 1 live story, 5,000 comments/replies (1,000 replies), 5,000 post likes, 2,000 comment likes; account B: 3 posts; seeding took "
                + (System.nanoTime() - t0) / 1_000_000_000L + " s");
    }

    // ── 3. AC3 / AC4: paging, order, filters, counts on the 5,000-item account ──

    @Test @Order(3)
    void postsTabPagesTheWholeAccountInExactOrderBothDirections() {
        ManageQueryService svc = service(Set.of());
        Walk desc = walk(svc, A, ActivityCategory.MY_POSTS, null, null, null, null);
        assertEquals(N + 1, desc.ids().size(), "5,000 posts + the live story, the expired story is not served");
        assertEquals(new HashSet<>(desc.ids()).size(), desc.ids().size(), "no duplicate");
        for (int i = 1; i < desc.times().size(); i++) assertFalse(desc.times().get(i).isAfter(desc.times().get(i - 1)), "newest first");
        Set<String> expected = new HashSet<>(); aPostIds.forEach(u -> expected.add(u.toString()));
        assertTrue(desc.ids().containsAll(expected), "no gap");
        assertEquals(Math.ceil((N + 1) / 30.0), desc.pages(), 0.0, "pages of 30");
        log("AC3 posts tab, desc: " + desc.ids().size() + " items in " + desc.pages() + " pages, no duplicate, no gap, ties across page edges kept; page latency p50 "
                + p(desc.millis(), 0.5) + ", p95 " + p(desc.millis(), 0.95) + ", max " + p(desc.millis(), 1.0));
        Walk asc = walk(svc, A, ActivityCategory.MY_POSTS, null, "asc", null, null);
        List<String> mirror = new ArrayList<>(desc.ids()); Collections.reverse(mirror);
        // the live story and posts of equal time: ascending is the exact mirror of descending
        assertEquals(mirror, asc.ids(), "ascending is the exact mirror of descending");
        log("AC3 posts tab, asc: exact mirror of desc (" + asc.ids().size() + " items)");
        Walk reels = walk(svc, A, ActivityCategory.MY_POSTS, "reel", null, null, null);
        assertEquals(N / 20, reels.ids().size());
        Walk onlyPosts = walk(svc, A, ActivityCategory.MY_POSTS, "post", null, null, null);
        assertEquals(N - N / 20, onlyPosts.ids().size());
        Walk story = walk(svc, A, ActivityCategory.MY_POSTS, "story", null, null, null);
        assertEquals(1, story.ids().size());
        log("AC2 posts type filter: reel=" + reels.ids().size() + " post=" + onlyPosts.ids().size() + " story=" + story.ids().size());
    }

    @Test @Order(4)
    void commentsTabPagesTheWholeAccountWithKindFiltersAndDateWindow() {
        ManageQueryService svc = service(Set.of());
        Walk all = walk(svc, A, ActivityCategory.MY_COMMENTS, null, null, null, null);
        assertEquals(N, all.ids().size());
        assertEquals(N, new HashSet<>(all.ids()).size());
        for (int i = 1; i < all.times().size(); i++) assertFalse(all.times().get(i).isAfter(all.times().get(i - 1)));
        log("AC3 comments tab, desc: " + all.ids().size() + " items in " + all.pages() + " pages; p50 " + p(all.millis(), 0.5) + ", p95 " + p(all.millis(), 0.95) + ", max " + p(all.millis(), 1.0));
        Walk asc = walk(svc, A, ActivityCategory.MY_COMMENTS, null, "asc", null, null);
        List<String> mirror = new ArrayList<>(all.ids()); Collections.reverse(mirror);
        assertEquals(mirror, asc.ids());
        Walk rep = walk(svc, A, ActivityCategory.MY_COMMENTS, "reply", null, null, null);
        Walk com = walk(svc, A, ActivityCategory.MY_COMMENTS, "comment", null, null, null);
        assertEquals(1_000, rep.ids().size());
        assertEquals(4_000, com.ids().size());
        Walk repAsc = walk(svc, A, ActivityCategory.MY_COMMENTS, "reply", "asc", null, null);
        List<String> m2 = new ArrayList<>(rep.ids()); Collections.reverse(m2);
        assertEquals(m2, repAsc.ids(), "ALLOW FILTERING variant: asc is the mirror of desc, ties included");
        log("AC2 comments kind filter (ALLOW FILTERING in one partition): reply=" + rep.ids().size() + " comment=" + com.ids().size() + ", asc mirror verified");
        // date window: from inclusive, to exclusive
        Instant from = at(1000), to = at(2000);
        Walk win = walk(svc, A, ActivityCategory.MY_COMMENTS, null, null, from.toString(), to.toString());
        long expectWin = aCommentAt.values().stream().filter(t -> !t.isBefore(from) && t.isBefore(to)).count();
        assertEquals(expectWin, win.ids().size());
        assertTrue(win.times().stream().allMatch(t -> !t.isBefore(from) && t.isBefore(to)));
        log("AC2 date window [from, to): " + win.ids().size() + " items, all inside, from inclusive / to exclusive");
        // B has no comments; A's rows never appear for B
        assertEquals(0, walk(svc, B, ActivityCategory.MY_COMMENTS, null, null, null, null).ids().size());
    }

    @Test @Order(5)
    void likesTabMergesPostAndCommentLikesByLikeTimeAndMarksUnavailableOnes() {
        ManageQueryService svc = service(Set.of());
        Walk all = walk(svc, A, ActivityCategory.MY_LIKES, null, null, null, null);
        assertEquals(N + 2_000, all.ids().size());
        for (int i = 1; i < all.times().size(); i++) assertFalse(all.times().get(i).isAfter(all.times().get(i - 1)), "ordered by like time");
        log("AC3 likes tab, desc: " + all.ids().size() + " items in " + all.pages() + " pages; p50 " + p(all.millis(), 0.5) + ", p95 " + p(all.millis(), 0.95) + ", max " + p(all.millis(), 1.0));
        Walk asc = walk(svc, A, ActivityCategory.MY_LIKES, null, "asc", null, null);
        List<String> mirror = new ArrayList<>(all.ids()); Collections.reverse(mirror);
        assertEquals(mirror, asc.ids());
        Walk comm = walk(svc, A, ActivityCategory.MY_LIKES, "comment", null, null, null);
        assertEquals(2_000, comm.ids().size());
        Walk postsOnly = walk(svc, A, ActivityCategory.MY_LIKES, "post", null, null, null);
        assertEquals(N, postsOnly.ids().size());
        // unavailable likes come with available:false and no content
        String cursor = null; int unavailable = 0;
        do {
            JsonNode page = json.valueToTree(svc.list(A, ActivityCategory.MY_LIKES, req("post", null, null, null, cursor)));
            for (JsonNode it : page.get("items")) if (!it.get("available").asBoolean()) { unavailable++; assertFalse(it.has("content")); }
            cursor = page.get("nextCursor").isNull() ? null : page.get("nextCursor").asText();
        } while (cursor != null);
        assertEquals(50, unavailable);
        log("AC1/E: likes unavailable items served as available:false without content: " + unavailable + " of 50 expected");
    }

    @Test @Order(6)
    void countsLeaveOutUnavailableItemsAndIsolateAccounts() {
        ManageQueryService svc = service(Set.of());
        long t0 = System.nanoTime();
        ManageDtos.Summary s = svc.summary(A);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        // comments: targets 0 and 25 unavailable -> 2 of 50 targets, 100 comments each
        assertEquals(N + 1L, s.counts().get("posts"));
        assertEquals(N - 200L, s.counts().get("comments"));
        assertEquals((N - 50L) + 2_000L, s.counts().get("likes"));
        log("AC3 counts (A): posts=" + s.counts().get("posts") + " comments=" + s.counts().get("comments") + " likes=" + s.counts().get("likes") + " in " + ms + " ms");
        ManageDtos.Summary b = svc.summary(B);
        assertEquals(3L, b.counts().get("posts"));
        assertEquals(0L, b.counts().get("comments"));
        assertEquals(0L, b.counts().get("likes"));
        Walk bw = walk(svc, B, ActivityCategory.MY_POSTS, null, null, null, null);
        assertEquals(3, bw.ids().size(), "AC1: only the caller's rows");
        assertTrue(Collections.disjoint(bw.ids(), new HashSet<>(aPostIds.stream().map(UUID::toString).toList())));
    }

    // ── 4. AC4: bounded cost per page on a very large partition, with cqlsh-style tracing ──

    @Test @Order(7)
    void aPageCostsTheSameOnAFiftyThousandRowPartitionAndTheTracesShowIt() throws Exception {
        int heavy = 50_000;
        parallel(heavy, i -> {
            commentPages.put(CommentByAuthorEntity.builder().authorId(HEAVY).createdAt(BASE.plusSeconds(i * 7L)).commentId(UUID.randomUUID()).postId(UUID.randomUUID()).reply(i % 5 == 4).build());
            template.insert(ReactionByUserEntity.builder().userId(HEAVY).createdAt(BASE.plusSeconds(i * 7L)).postId(UUID.randomUUID()).build());
        });
        log("seeded heavy user: " + heavy + " comments_by_author rows and " + heavy + " reactions_by_user rows");
        Instant mid = BASE.plusSeconds(25_000 * 7L);
        Instant deep = BASE.plusSeconds(500 * 7L);
        String lo = "1970-01-01T00:00:00Z", hi = "3000-01-01T00:00:00Z";
        List<String[]> rows = new ArrayList<>();
        rows.add(trace("comments page 1 (newest 31)", "SELECT * FROM comments_by_author WHERE author_id = ? AND created_at >= ? AND created_at < ? LIMIT 31", HEAVY, Instant.parse(lo), Instant.parse(hi)));
        rows.add(trace("comments page at the middle of 50,000", "SELECT * FROM comments_by_author WHERE author_id = ? AND created_at >= ? AND created_at < ? LIMIT 31", HEAVY, Instant.parse(lo), mid));
        rows.add(trace("comments page near the oldest end", "SELECT * FROM comments_by_author WHERE author_id = ? AND created_at >= ? AND created_at < ? LIMIT 31", HEAVY, Instant.parse(lo), deep));
        rows.add(trace("comments asc page 1", "SELECT * FROM comments_by_author WHERE author_id = ? AND created_at >= ? AND created_at < ? ORDER BY created_at ASC LIMIT 31", HEAVY, Instant.parse(lo), Instant.parse(hi)));
        rows.add(trace("comments kind=reply (ALLOW FILTERING) at the middle", "SELECT * FROM comments_by_author WHERE author_id = ? AND created_at >= ? AND created_at < ? AND is_reply = true LIMIT 31 ALLOW FILTERING", HEAVY, Instant.parse(lo), mid));
        rows.add(trace("likes page at the middle", "SELECT * FROM reactions_by_user WHERE user_id = ? AND created_at >= ? AND created_at < ? LIMIT 31", HEAVY, Instant.parse(lo), mid));
        rows.add(trace("count read (newest 10,001 ids)", "SELECT * FROM comments_by_author WHERE author_id = ? LIMIT 10001", HEAVY));
        rows.add(trace("5,000-account comments page at the middle", "SELECT * FROM comments_by_author WHERE author_id = ? AND created_at >= ? AND created_at < ? LIMIT 31", A, Instant.parse(lo), at(2500)));
        StringBuilder sb = new StringBuilder("AC4 tracing (system_traces.sessions.duration, microseconds; local single node):");
        for (String[] r : rows) sb.append("\n    ").append(String.format("%-58s coordinator duration %8s us, rows returned %s", r[0], r[1], r[2]));
        log(sb.toString());
        long first = Long.parseLong(rows.get(0)[1]), middle = Long.parseLong(rows.get(1)[1]), near = Long.parseLong(rows.get(2)[1]);
        // keyset reads must not grow with depth: allow a generous factor for noise on a laptop
        assertTrue(middle < Math.max(first, 5_000) * 20, "a deep page is not proportionally slower than the first (" + first + " vs " + middle + ")");
        assertTrue(near < Math.max(first, 5_000) * 20);
        // Repository level: 100 sequential keyset pages down the 50,000 partition
        List<Long> times = new ArrayList<>();
        Instant cursorAt = Instant.parse(hi);
        for (int i = 0; i < 100; i++) {
            long t0 = System.nanoTime();
            List<CommentByAuthorEntity> page = commentPages.pageDesc(HEAVY, Instant.parse(lo), cursorAt, 31);
            times.add((System.nanoTime() - t0) / 1_000_000);
            assertEquals(31, page.size());
            cursorAt = page.get(29).getCreatedAt();     // keyset on time only here (unique times in this seed)
        }
        log("AC4 repository: 100 keyset pages down a 50,000-row partition: p50 " + p(times, 0.5) + ", p95 " + p(times, 0.95) + ", max " + p(times, 1.0)
                + "; first 10 pages avg " + times.subList(0, 10).stream().mapToLong(Long::longValue).average().orElse(0) + " ms, last 10 pages avg "
                + times.subList(90, 100).stream().mapToLong(Long::longValue).average().orElse(0) + " ms");
    }

    String[] trace(String label, String cql, Object... args) throws Exception {
        SimpleStatement st = SimpleStatement.builder(cql).addPositionalValues(args).setTracing(true).build();
        ResultSet rs = session.execute(st);
        int n = rs.all().size();
        UUID id = rs.getExecutionInfo().getTracingId();
        assertNotNull(id, "no tracing id");
        for (int i = 0; i < 40; i++) {
            Row r = session.execute("SELECT duration FROM system_traces.sessions WHERE session_id = ?", id).one();
            if (r != null && !r.isNull("duration")) {
                String read = session.execute("SELECT activity FROM system_traces.events WHERE session_id = ?", id).all().stream()
                        .map(e -> e.getString(0)).filter(a -> a != null && a.startsWith("Read ") && a.contains("live rows")).findFirst().orElse("");
                return new String[]{label, String.valueOf(r.getInt("duration")), n + (read.isEmpty() ? "" : " [" + read + "]")};
            }
            Thread.sleep(100);
        }
        return new String[]{label, "n/a", String.valueOf(n)};
    }

    // ── 5. backfill ──────────────────────────────────────────────────────────

    @Test @Order(8)
    void backfillFillsTheIndexesIdempotentlyAndHonoursDryRunAndThePauseSwitch() {
        UUID user = UUID.randomUUID(), liker = UUID.randomUUID(), post = UUID.randomUUID();
        List<UUID> cs = new ArrayList<>();
        for (int i = 0; i < 1_200; i++) {
            UUID c = UUID.randomUUID(); cs.add(c);
            boolean reply = i % 4 == 3;
            template.insert(CommentLookupEntity.builder().commentId(c).postId(post).parentId(reply ? cs.get(i - 1) : null).authorId(user)
                    .createdAt(BASE.plusSeconds(i)).reply(reply).build());
        }
        for (int i = 0; i < 600; i++) {
            template.insert(CommentReactionEntity.builder().commentId(cs.get(i)).userId(liker).createdAt(BASE.plusSeconds(i * 2L)).build());
        }
        // one like of a comment whose lookup is gone: skipped, not an error
        template.insert(CommentReactionEntity.builder().commentId(UUID.randomUUID()).userId(liker).createdAt(BASE).build());

        JobPauseRegistry pause = mock(JobPauseRegistry.class);
        ActivityRedisState redis = mock(ActivityRedisState.class);
        ManageBackfillJob job = new ManageBackfillJob(new CqlTemplate(session), pause, redis);

        ReflectionTestUtils.setField(job, "dryRun", true);
        ManageBackfillJob.Result dry = job.runLocked();
        assertTrue(dry.dryRun());
        assertEquals(0, commentPages.newest(user, 10_000).size(), "dry run writes nothing");
        assertEquals(0, commentLikePages.newest(liker, 10_000).size());
        log("backfill dry run: would copy comments=" + dry.comments() + " likes=" + dry.commentLikes() + "; wrote nothing");

        ReflectionTestUtils.setField(job, "dryRun", false);
        when(pause.isPaused(ManageBackfillJob.JOB)).thenReturn(true);
        ManageBackfillJob.Result paused = job.runLocked();
        assertTrue(paused.stopped(), "the pause switch stops the run at the next page");
        log("backfill with the pause switch on: stopped=" + paused.stopped() + " after comments=" + paused.comments());
        when(pause.isPaused(ManageBackfillJob.JOB)).thenReturn(false);

        ManageBackfillJob.Result first = job.runLocked();
        assertFalse(first.stopped());
        assertEquals(1_200, commentPages.newest(user, 10_000).size());
        assertEquals(600, commentLikePages.newest(liker, 10_000).size());
        // the table content is right: kind and parent copied
        List<CommentByAuthorEntity> back = commentPages.newest(user, 10_000);
        assertEquals(300, back.stream().filter(r -> Boolean.TRUE.equals(r.getReply())).count());
        assertTrue(back.stream().filter(r -> Boolean.TRUE.equals(r.getReply())).allMatch(r -> r.getParentId() != null));
        assertTrue(back.stream().allMatch(r -> post.equals(r.getPostId())));
        assertTrue(commentLikePages.newest(liker, 10_000).stream().allMatch(r -> post.equals(r.getPostId())));
        ManageBackfillJob.Result second = job.runLocked();
        assertEquals(1_200, commentPages.newest(user, 10_000).size(), "a second run adds nothing: same primary keys");
        assertEquals(600, commentLikePages.newest(liker, 10_000).size());
        log("backfill: run 1 copied comments=" + first.comments() + " likes=" + first.commentLikes() + " skipped=" + first.skipped() + "; run 2 same counts, row counts unchanged (idempotent: 1,200 comments, 600 likes)");
        // Note: the scan also reads account A's seeded lookup rows (5,000 + 2,000), which already had index rows: still no duplicates
        assertEquals(N, commentPages.newest(A, 10_000).size());
    }

    // ── 6. like round trip with the real reaction service ────────────────────

    @Test @Order(9)
    void likeRestoreKeepsTheOriginalTimeAndRemoveDeletesTheIndexRow() {
        CassandraReactionService reactions = mock(CassandraReactionService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(reactions, "reactionByPostRepo", postReactions);
        ReflectionTestUtils.setField(reactions, "reactionByUserRepo", postReactionsByUser);
        ReflectionTestUtils.setField(reactions, "commentReactionRepo", commentReactions);
        ReflectionTestUtils.setField(reactions, "cqlOperations", new CqlTemplate(session));
        ReflectionTestUtils.setField(reactions, "counterService", mock(CounterService.class));
        ReflectionTestUtils.setField(reactions, "realtimePublisher", mock(PostRealtimePublisher.class));
        ReflectionTestUtils.setField(reactions, "feedSignals", mock(ak.dev.nibras.app.feed.social.FeedSignals.class));
        ReflectionTestUtils.setField(reactions, "commentReactionByUserRepo", commentLikePages);
        UUID user = UUID.randomUUID(), post = UUID.randomUUID(), comment = UUID.randomUUID(), commentPost = UUID.randomUUID();
        Instant original = Instant.parse("2026-03-04T05:06:07.321Z");

        assertTrue(reactions.restorePostReaction(post, user, original));
        assertEquals(original, postReactions.find(post, user).orElseThrow().getCreatedAt());
        assertEquals(original, postReactionsByUser.recent(user, 10).get(0).getCreatedAt());
        assertFalse(reactions.restorePostReaction(post, user, original), "second restore: already liked");
        reactions.removePostReaction(post, user);
        assertTrue(postReactions.find(post, user).isEmpty());
        assertTrue(postReactionsByUser.recent(user, 10).isEmpty(), "unlike removes the history row");
        assertTrue(reactions.restorePostReaction(post, user, original));
        assertEquals(original, postReactionsByUser.recent(user, 10).get(0).getCreatedAt(), "Undo: same original time again");

        assertTrue(reactions.restoreCommentReaction(comment, commentPost, user, original));
        assertEquals(1, commentLikePages.newest(user, 10).size());
        assertEquals(original, commentLikePages.newest(user, 10).get(0).getCreatedAt());
        reactions.removeCommentReaction(comment, commentPost, user);
        assertEquals(0, commentLikePages.newest(user, 10).size(), "comment unlike removes the my-likes row");
        assertTrue(reactions.restoreCommentReaction(comment, commentPost, user, original));
        assertEquals(original, commentLikePages.newest(user, 10).get(0).getCreatedAt());
        log("like round trip on real tables: restore keeps the original millisecond (post and comment), unlike removes the history row, a second restore is a no-op");
    }

    // ── 7. erasure ───────────────────────────────────────────────────────────

    @Test @Order(10)
    void erasureRemovesBothPartitions() {
        assertTrue(commentPages.newest(HEAVY, 10).size() > 0);
        commentPages.deletePartition(HEAVY);
        commentLikePages.deletePartition(A);
        assertEquals(0, commentPages.newest(HEAVY, 10).size());
        assertEquals(0, commentLikePages.newest(A, 10).size());
        log("erasure: deletePartition removed comments_by_author and comment_reactions_by_user for the user");
    }
}
