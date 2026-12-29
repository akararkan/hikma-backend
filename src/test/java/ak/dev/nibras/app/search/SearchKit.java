package ak.dev.nibras.app.search;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.social.EligibilityService;
import ak.dev.nibras.app.feed.social.RelationshipService;
import ak.dev.nibras.app.feed.social.SocialContextService;
import ak.dev.nibras.app.feed.store.ProfileLookup;
import ak.dev.nibras.app.feed.store.TopicScoreStore;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostCounterEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostCounterRepository;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import ak.dev.nibras.app.post.dto.AuthorSummary;
import ak.dev.nibras.app.post.dto.FeedItemResponse;
import ak.dev.nibras.app.search.api.*;
import ak.dev.nibras.app.search.enrich.EnrichmentStore;
import ak.dev.nibras.app.search.index.PgSearchEngine;
import ak.dev.nibras.app.search.index.SearchEngine;
import ak.dev.nibras.app.search.index.SearchIndexer;
import ak.dev.nibras.app.search.tag.TagService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Assumptions;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import java.time.Instant;
import java.util.*;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * The real search stack over the LOCAL development database, inside ONE transaction that is always rolled back — nothing persists.
 * Cassandra, Redis, the feed's social graph and the hydrator are mocks; PostgreSQL, the normalizer, tags, the indexer, the engine,
 * the ranker and the search service are the production classes. Skipped when the database or migration 019 is absent.
 */
public final class SearchKit {

    public final SearchProperties props = new SearchProperties();
    public NamedParameterJdbcTemplate jdbc;
    public PgSearchEngine engine;
    public TagService tags;
    public SearchIndexer indexer;
    public SearchService search;
    public VisibilityGate gate;
    public QueryLogService logs;
    public FeedbackService feedback;
    public SuggestionService suggestions;
    public TrendingService trending;
    public PeopleSearch people;
    public EnrichmentStore enrichment;
    public final Map<UUID, PostByIdEntity> posts = new LinkedHashMap<>();
    public final Map<UUID, PostCounterEntity> counters = new HashMap<>();
    public final Set<UUID> denied = new HashSet<>();
    public final Map<String, UUID> byKey = new LinkedHashMap<>();
    public final Map<UUID, String> keyOf = new HashMap<>();
    public final Map<UUID, ProfileLookup.Profile> profiles = new HashMap<>();

    private DataSourceTransactionManager tm;
    private TransactionStatus tx;

    public static SearchKit open() {
        SearchKit k = new SearchKit();
        DriverManagerDataSource ds = new DriverManagerDataSource(System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/irc"),
                System.getenv().getOrDefault("DB_USERNAME", "khi"), System.getenv().getOrDefault("DB_PASSWORD", ""));
        try { ds.getConnection().close(); } catch (Exception e) { Assumptions.abort("no local database"); }
        k.tm = new DataSourceTransactionManager(ds);
        k.jdbc = new NamedParameterJdbcTemplate(ds);
        Integer n = k.jdbc.getJdbcTemplate().queryForObject("SELECT count(*) FROM information_schema.tables WHERE table_name IN ('tags','search_documents','search_vocab','suggestion_terms','trending_tags')", Integer.class);
        Assumptions.assumeTrue(n != null && n == 5, "migration 019 not applied in this database");
        k.tx = k.tm.getTransaction(new DefaultTransactionDefinition());
        k.isolateFromAmbientData();
        k.wire();
        return k;
    }

    /**
     * Every table the search stack reads or writes. Inside the test transaction each one is SHADOWED by an empty TEMP twin
     * ({@code pg_temp} comes first in the search path and the twin vanishes with the transaction), so the tests see only their
     * own fixtures: the ~300 real documents / ~400 tags / vocabulary of the shared development database can neither change an
     * assertion nor be touched, locked or deleted by a test. {@code users}, {@code user_profiles} and {@code user_blocks} stay real
     * (read-only joins). No search table carries seed data (migration 019 inserts none), so empty twins are faithful.
     */
    static final List<String> SEARCH_TABLES = List.of("search_documents", "search_vocab", "search_enrichment", "search_people",
            "search_query_log", "search_reindex_state", "search_feedback", "search_judgments", "search_sensitive_terms",
            "search_support_cards", "user_search_settings", "user_search_history", "suggestion_terms", "trending_tags",
            "tag_stats_hourly", "tag_follows", "tag_aliases", "tag_admin_audit", "content_tags", "tags");

    private void isolateFromAmbientData() {
        for (String t : SEARCH_TABLES)
            jdbc.getJdbcTemplate().execute("CREATE TEMP TABLE " + t + " (LIKE public." + t + " INCLUDING ALL) ON COMMIT DROP");
    }

    public void close() { if (tx != null && !tx.isCompleted()) tm.rollback(tx); }

    @SuppressWarnings("unchecked")
    private void wire() {
        ObjectMapper mapper = new ObjectMapper();
        engine = new PgSearchEngine(jdbc, mapper);
        tags = new TagService(jdbc, props, mock(org.springframework.context.ApplicationEventPublisher.class));
        enrichment = new EnrichmentStore(jdbc);

        PostByIdRepository postRepo = mock(PostByIdRepository.class);
        when(postRepo.findById(any(UUID.class))).thenAnswer(i -> Optional.ofNullable(posts.get(i.getArgument(0))));
        when(postRepo.findAllById(any())).thenAnswer(i -> { List<PostByIdEntity> out = new ArrayList<>(); for (UUID id : (Iterable<UUID>) i.getArgument(0)) if (posts.containsKey(id)) out.add(posts.get(id)); return out; });
        ProfileLookup lookup = mock(ProfileLookup.class);
        when(lookup.one(any())).thenAnswer(i -> profile(i.getArgument(0)));
        when(lookup.bulk(any())).thenAnswer(i -> { Map<UUID, ProfileLookup.Profile> m = new HashMap<>(); for (UUID id : (Collection<UUID>) i.getArgument(0)) m.put(id, profile(id)); return m; });
        ObjectProvider<ak.dev.nibras.app.moderation.workflow.PostPublicationGate> noGate = mock(ObjectProvider.class);
        indexer = new SearchIndexer(postRepo, tags, engine, lookup, jdbc, props, enrichment, noGate, new SimpleMeterRegistry());

        gate = mock(VisibilityGate.class);
        when(gate.check(any(), any())).thenAnswer(i -> {
            Map<UUID, PostByIdEntity> ok = new LinkedHashMap<>();
            Map<UUID, String> no = new HashMap<>();
            for (UUID id : (Collection<UUID>) i.getArgument(1)) {
                PostByIdEntity p = posts.get(id);
                if (p == null) no.put(id, "MISSING"); else if (denied.contains(id)) no.put(id, "DENIED"); else ok.put(id, p);
            }
            return new VisibilityGate.Verdict(ok, no);
        });
        PostCounterRepository counterRepo = mock(PostCounterRepository.class);
        when(counterRepo.findAllById(any())).thenAnswer(i -> { List<PostCounterEntity> out = new ArrayList<>(); for (UUID id : (Iterable<UUID>) i.getArgument(0)) if (counters.containsKey(id)) out.add(counters.get(id)); return out; });
        PostHydrator hydrator = mock(PostHydrator.class);
        when(hydrator.hydrateByIds(any())).thenAnswer(i -> { List<FeedItemResponse> out = new ArrayList<>(); for (UUID id : (List<UUID>) i.getArgument(0)) { PostByIdEntity p = posts.get(id); if (p != null) out.add(item(p)); } return out; });

        EligibilityService elig = mock(EligibilityService.class);
        RelationshipService rel = mock(RelationshipService.class);
        SocialContextService soc = mock(SocialContextService.class);
        when(rel.graphOf(any())).thenAnswer(i -> new RelationshipService.Graph(i.getArgument(0), Set.of(), Set.of()));
        when(elig.filterFor(any())).thenAnswer(i -> new EligibilityService.ViewerFilter(i.getArgument(0), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of()));
        when(soc.assemble(any(), any(), any(), any())).thenReturn(Map.of());
        TopicScoreStore topics = mock(TopicScoreStore.class);
        when(topics.of(any())).thenReturn(Map.of());

        StringRedisTemplate redis = mock(StringRedisTemplate.class);          // no ops: caches and snapshots are optional and degrade to keyset paging
        SnapshotStore snaps = new SnapshotStore(redis, mapper, props);
        logs = new QueryLogService(jdbc, props);
        people = new PeopleSearch(jdbc, lookup);
        feedback = new FeedbackService(jdbc, props);
        SensitiveGuard sensitive = new SensitiveGuard(props, jdbc);
        suggestions = new SuggestionService(jdbc, props, tags, people, logs, sensitive, redis, mapper);
        trending = new TrendingService(jdbc, props, tags, sensitive);
        search = new SearchService(props, engine, tags, gate, counterRepo, hydrator, lookup, elig, rel, soc, topics, new FeedProperties(), snaps, logs, people, feedback, sensitive, suggestions, trending, jdbc, new SimpleMeterRegistry());
    }

    private ProfileLookup.Profile profile(UUID id) {
        return profiles.computeIfAbsent(id, k -> new ProfileLookup.Profile(k, "user" + k.toString().substring(0, 6), "User " + k.toString().substring(0, 4), null, "SCHOLAR", false, true, "EN", null));
    }

    private FeedItemResponse item(PostByIdEntity p) {
        PostCounterEntity c = counters.get(p.getId());
        return new FeedItemResponse(p.getId(), p.getAuthorId(), new AuthorSummary(p.getAuthorId(), "u", "U", null), "POST", p.getPostType(), p.getTextContent(), null, null,
                c == null ? 0 : c.getReactionCount(), c == null ? 0 : c.getCommentCount(), c == null ? 0 : c.getViewCount(), c == null ? 0 : c.getSaveCount(), c == null ? 0 : c.getShareCount(), false, false, p.getCreatedAt());
    }

    /** Adds a synthetic post to the "Cassandra" mock, indexes it through the PRODUCTION indexer, and returns its id. */
    public UUID add(String key, UUID author, String text, String postType, long views, long likes, long comments, long shares, long saves, int ageDays) {
        UUID id = UUID.nameUUIDFromBytes(("synthetic:" + key).getBytes());
        Instant at = Instant.now().minusSeconds(ageDays * 86_400L + 60);
        posts.put(id, PostByIdEntity.builder().id(id).authorId(author).postType(postType).status("PUBLISHED").visibility("PUBLIC").textContent(text)
                .createdAt(at).updatedAt(at).mediaUrls(List.of()).mediaTypes(List.of()).build());
        PostCounterEntity c = new PostCounterEntity();
        c.setPostId(id); c.setViewCount(views); c.setReactionCount(likes); c.setCommentCount(comments); c.setShareCount(shares); c.setSaveCount(saves);
        counters.put(id, c);
        byKey.put(key, id); keyOf.put(id, key);
        indexer.indexPost(id, false);
        return id;
    }

    public List<UUID> ids(SearchDtos.SearchResponse r) {
        List<UUID> out = new ArrayList<>();
        for (SearchDtos.Section s : r.sections()) if ("CONTENT".equals(s.type())) for (SearchDtos.ContentItem it : s.items()) out.add(it.id());
        return out;
    }

    public SearchService.Request req(String q) { return new SearchService.Request(q, "all", null, null, null, null, 50, false); }

    public SearchEngine.Health health() { return engine.health(); }
}
