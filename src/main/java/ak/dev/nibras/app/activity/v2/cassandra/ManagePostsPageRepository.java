package ak.dev.nibras.app.activity.v2.cassandra;

import ak.dev.nibras.app.post.cassandra.entity.PostByAuthorEntity;
import org.springframework.data.cassandra.core.mapping.MapId;
import org.springframework.data.cassandra.repository.CassandraRepository;
import org.springframework.data.cassandra.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Read-only keyset pages over the existing {@code posts_by_author} (my posts and reels). Clustering is
 * {@code (created_at DESC, post_id ASC)}; ties break on {@code post_id}. The {@code Reels} variants keep only
 * {@code post_type = 'REEL'} (a filter on a regular column inside one partition, hence ALLOW FILTERING). Writes stay in
 * {@code CassandraPostService}.
 */
@Repository
public interface ManagePostsPageRepository extends CassandraRepository<PostByAuthorEntity, MapId> {

    @Query("SELECT * FROM posts_by_author WHERE author_id = :u AND created_at >= :from AND created_at < :to LIMIT :n")
    List<PostByAuthorEntity> pageDesc(@Param("u") UUID u, @Param("from") Instant from, @Param("to") Instant to, @Param("n") int n);

    @Query("SELECT * FROM posts_by_author WHERE author_id = :u AND created_at >= :from AND created_at < :to " +
           "ORDER BY created_at ASC LIMIT :n")
    List<PostByAuthorEntity> pageAsc(@Param("u") UUID u, @Param("from") Instant from, @Param("to") Instant to, @Param("n") int n);

    @Query("SELECT * FROM posts_by_author WHERE author_id = :u AND created_at = :at AND post_id > :id LIMIT :n")
    List<PostByAuthorEntity> tiesDesc(@Param("u") UUID u, @Param("at") Instant at, @Param("id") UUID id, @Param("n") int n);

    @Query("SELECT * FROM posts_by_author WHERE author_id = :u AND created_at = :at AND post_id < :id " +
           "ORDER BY created_at ASC, post_id DESC LIMIT :n")
    List<PostByAuthorEntity> tiesAsc(@Param("u") UUID u, @Param("at") Instant at, @Param("id") UUID id, @Param("n") int n);

    @Query("SELECT * FROM posts_by_author WHERE author_id = :u AND created_at >= :from AND created_at < :to " +
           "AND post_type = 'REEL' LIMIT :n ALLOW FILTERING")
    List<PostByAuthorEntity> reelsPageDesc(@Param("u") UUID u, @Param("from") Instant from, @Param("to") Instant to, @Param("n") int n);

    @Query("SELECT * FROM posts_by_author WHERE author_id = :u AND created_at >= :from AND created_at < :to " +
           "AND post_type = 'REEL' ORDER BY created_at ASC LIMIT :n ALLOW FILTERING")
    List<PostByAuthorEntity> reelsPageAsc(@Param("u") UUID u, @Param("from") Instant from, @Param("to") Instant to, @Param("n") int n);

    @Query("SELECT * FROM posts_by_author WHERE author_id = :u AND created_at = :at AND post_id > :id " +
           "AND post_type = 'REEL' LIMIT :n ALLOW FILTERING")
    List<PostByAuthorEntity> reelsTiesDesc(@Param("u") UUID u, @Param("at") Instant at, @Param("id") UUID id, @Param("n") int n);

    @Query("SELECT * FROM posts_by_author WHERE author_id = :u AND created_at = :at AND post_id < :id " +
           "AND post_type = 'REEL' ORDER BY created_at ASC, post_id DESC LIMIT :n ALLOW FILTERING")
    List<PostByAuthorEntity> reelsTiesAsc(@Param("u") UUID u, @Param("at") Instant at, @Param("id") UUID id, @Param("n") int n);

    /**
     * The tab count: only the key columns, capped. (A bare {@code SELECT post_id} returning {@code List<UUID>} fails to map in a
     * repository of another entity type: found by the live test, docs/activity-manage/LIVE_TEST.md.)
     */
    @Query("SELECT author_id, created_at, post_id FROM posts_by_author WHERE author_id = :u LIMIT :n")
    List<PostByAuthorEntity> newestIds(@Param("u") UUID u, @Param("n") int n);
}
