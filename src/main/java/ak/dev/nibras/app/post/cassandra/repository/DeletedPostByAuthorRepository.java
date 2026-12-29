package ak.dev.nibras.app.post.cassandra.repository;

import ak.dev.nibras.app.post.cassandra.entity.DeletedPostByAuthorEntity;
import org.springframework.data.cassandra.core.mapping.MapId;
import org.springframework.data.cassandra.repository.CassandraRepository;
import org.springframework.data.cassandra.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Repository
public interface DeletedPostByAuthorRepository extends CassandraRepository<DeletedPostByAuthorEntity, MapId> {

    /** Newest deletion first. */
    @Query("SELECT * FROM posts_deleted_by_author WHERE author_id = :authorId LIMIT :pageSize")
    List<DeletedPostByAuthorEntity> firstPage(@Param("authorId") UUID authorId, @Param("pageSize") int pageSize);

    @Query("SELECT * FROM posts_deleted_by_author WHERE author_id = :authorId AND deleted_at < :cursor LIMIT :pageSize")
    List<DeletedPostByAuthorEntity> nextPage(@Param("authorId") UUID authorId, @Param("cursor") Instant cursor,
                                             @Param("pageSize") int pageSize);

    @Query("DELETE FROM posts_deleted_by_author WHERE author_id = :authorId AND deleted_at = :deletedAt AND post_id = :postId")
    void deleteRow(@Param("authorId") UUID authorId, @Param("deletedAt") Instant deletedAt, @Param("postId") UUID postId);
}
