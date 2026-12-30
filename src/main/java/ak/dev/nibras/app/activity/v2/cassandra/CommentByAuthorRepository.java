package ak.dev.nibras.app.activity.v2.cassandra;

import org.springframework.data.cassandra.core.mapping.MapId;
import org.springframework.data.cassandra.repository.CassandraRepository;
import org.springframework.data.cassandra.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Keyset pages over {@code comments_by_author}: clustering {@code (created_at DESC, comment_id ASC)}; ties break on
 * {@code comment_id}. The {@code Kind} variants add {@code is_reply = :r} (a filter on a regular column inside one
 * partition, hence ALLOW FILTERING: only this author's partition is read).
 */
@Repository
public interface CommentByAuthorRepository extends CassandraRepository<CommentByAuthorEntity, MapId> {

    @Query("SELECT * FROM comments_by_author WHERE author_id = :u AND created_at >= :from AND created_at < :to LIMIT :n")
    List<CommentByAuthorEntity> pageDesc(@Param("u") UUID u, @Param("from") Instant from, @Param("to") Instant to, @Param("n") int n);

    @Query("SELECT * FROM comments_by_author WHERE author_id = :u AND created_at >= :from AND created_at < :to " +
           "ORDER BY created_at ASC LIMIT :n")
    List<CommentByAuthorEntity> pageAsc(@Param("u") UUID u, @Param("from") Instant from, @Param("to") Instant to, @Param("n") int n);

    @Query("SELECT * FROM comments_by_author WHERE author_id = :u AND created_at = :at AND comment_id > :id LIMIT :n")
    List<CommentByAuthorEntity> tiesDesc(@Param("u") UUID u, @Param("at") Instant at, @Param("id") UUID id, @Param("n") int n);

    @Query("SELECT * FROM comments_by_author WHERE author_id = :u AND created_at = :at AND comment_id < :id " +
           "ORDER BY created_at ASC, comment_id DESC LIMIT :n")
    List<CommentByAuthorEntity> tiesAsc(@Param("u") UUID u, @Param("at") Instant at, @Param("id") UUID id, @Param("n") int n);

    @Query("SELECT * FROM comments_by_author WHERE author_id = :u AND created_at >= :from AND created_at < :to " +
           "AND is_reply = :r LIMIT :n ALLOW FILTERING")
    List<CommentByAuthorEntity> pageDescKind(@Param("u") UUID u, @Param("r") boolean reply, @Param("from") Instant from,
                                             @Param("to") Instant to, @Param("n") int n);

    @Query("SELECT * FROM comments_by_author WHERE author_id = :u AND created_at >= :from AND created_at < :to " +
           "AND is_reply = :r ORDER BY created_at ASC LIMIT :n ALLOW FILTERING")
    List<CommentByAuthorEntity> pageAscKind(@Param("u") UUID u, @Param("r") boolean reply, @Param("from") Instant from,
                                            @Param("to") Instant to, @Param("n") int n);

    @Query("SELECT * FROM comments_by_author WHERE author_id = :u AND created_at = :at AND comment_id > :id " +
           "AND is_reply = :r LIMIT :n ALLOW FILTERING")
    List<CommentByAuthorEntity> tiesDescKind(@Param("u") UUID u, @Param("r") boolean reply, @Param("at") Instant at,
                                             @Param("id") UUID id, @Param("n") int n);

    @Query("SELECT * FROM comments_by_author WHERE author_id = :u AND created_at = :at AND comment_id < :id " +
           "AND is_reply = :r ORDER BY created_at ASC, comment_id DESC LIMIT :n ALLOW FILTERING")
    List<CommentByAuthorEntity> tiesAscKind(@Param("u") UUID u, @Param("r") boolean reply, @Param("at") Instant at,
                                            @Param("id") UUID id, @Param("n") int n);

    /**
     * The write path. Not {@code save}: Spring Data's {@code save} writes every null column, and a top-level comment has no parent, so
     * it would leave one tombstone cell per comment in the author's partition (found by the live test: 4,000 tombstones in a
     * 5,000-row partition). These two inserts name only the columns that have a value.
     */
    @Query("INSERT INTO comments_by_author (author_id, created_at, comment_id, post_id, is_reply) VALUES (:u, :at, :id, :post, :r)")
    void putTopLevel(@Param("u") UUID u, @Param("at") Instant at, @Param("id") UUID id, @Param("post") UUID post, @Param("r") boolean reply);

    @Query("INSERT INTO comments_by_author (author_id, created_at, comment_id, post_id, parent_id, is_reply) VALUES (:u, :at, :id, :post, :parent, :r)")
    void putReply(@Param("u") UUID u, @Param("at") Instant at, @Param("id") UUID id, @Param("post") UUID post,
                  @Param("parent") UUID parent, @Param("r") boolean reply);

    default void put(CommentByAuthorEntity e) {
        boolean reply = Boolean.TRUE.equals(e.getReply());
        if (e.getParentId() == null) putTopLevel(e.getAuthorId(), e.getCreatedAt(), e.getCommentId(), e.getPostId(), reply);
        else putReply(e.getAuthorId(), e.getCreatedAt(), e.getCommentId(), e.getPostId(), e.getParentId(), reply);
    }

    /** Newest rows, capped: the tab count. */
    @Query("SELECT * FROM comments_by_author WHERE author_id = :u LIMIT :n")
    List<CommentByAuthorEntity> newest(@Param("u") UUID u, @Param("n") int n);

    @Query("DELETE FROM comments_by_author WHERE author_id = :u AND created_at = :at AND comment_id = :id")
    void deleteRow(@Param("u") UUID u, @Param("at") Instant at, @Param("id") UUID id);

    /** Account erasure: the whole partition. */
    @Query("DELETE FROM comments_by_author WHERE author_id = :u")
    void deletePartition(@Param("u") UUID u);
}
