package ak.dev.nibras.app.user.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import ak.dev.nibras.app.common.jdbc.Sql;
import ak.dev.nibras.app.common.jdbc.ObjectArrayRowMapper;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.user.entity.Notification;
import ak.dev.nibras.app.user.enums.NotificationType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface NotificationRepository extends JdbcRepo<Notification, UUID> {

    default Page<Notification> findByUserId(UUID userId, Pageable pageable) {
        return Paging.of(pageable,
                findByUserIdRows(userId, Paging.limit(pageable), Paging.offset(pageable)),
                () -> findByUserIdCount(userId));
    }

    @Query("""
        SELECT * FROM notifications
        WHERE user_id = :userId
        ORDER BY created_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<Notification> findByUserIdRows(@Param("userId") UUID userId,
            @Param("limit") int limit, @Param("offset") long offset);

    @Query("""
        SELECT COUNT(*) FROM notifications
        WHERE user_id = :userId
        """)
    long findByUserIdCount(@Param("userId") UUID userId);

    default Page<Notification> findUnreadByUserId(UUID userId, Pageable pageable) {
        return Paging.of(pageable,
                findUnreadByUserIdRows(userId, Paging.limit(pageable), Paging.offset(pageable)),
                () -> findUnreadByUserIdCount(userId));
    }

    @Query("""
        SELECT * FROM notifications
        WHERE user_id = :userId
          AND is_read = false
        ORDER BY created_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<Notification> findUnreadByUserIdRows(@Param("userId") UUID userId,
            @Param("limit") int limit, @Param("offset") long offset);

    @Query("""
        SELECT COUNT(*) FROM notifications
        WHERE user_id = :userId
          AND is_read = false
        """)
    long findUnreadByUserIdCount(@Param("userId") UUID userId);

    default Page<Notification> findByUserIdAndTypes(UUID userId, Collection<NotificationType> types, Pageable pageable) {
        String[] names = Sql.names(types);
        return Paging.of(pageable,
                findByUserIdAndTypesRows(userId, names, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countByUserIdAndTypes(userId, names));
    }

    @Query("""
        SELECT * FROM notifications
        WHERE user_id = :userId
          AND type = ANY(:types)
        ORDER BY created_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<Notification> findByUserIdAndTypesRows(@Param("userId") UUID userId, @Param("types") String[] types,
                                                @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM notifications WHERE user_id = :userId AND type = ANY(:types)")
    long countByUserIdAndTypes(@Param("userId") UUID userId, @Param("types") String[] types);

    @Query("SELECT COUNT(*) FROM notifications WHERE user_id = :userId AND is_read = :isRead")
    long countByUserIdAndIsRead(@Param("userId") UUID userId, @Param("isRead") boolean isRead);

    default long countByUserIdAndTypeInAndIsRead(UUID userId, Collection<NotificationType> types, boolean isRead) {
        return countByUserIdAndTypesAndIsRead(userId, Sql.names(types), isRead);
    }

    @Query("SELECT COUNT(*) FROM notifications WHERE user_id = :userId AND type = ANY(:types) AND is_read = :isRead")
    long countByUserIdAndTypesAndIsRead(@Param("userId") UUID userId, @Param("types") String[] types,
                                        @Param("isRead") boolean isRead);

    @Modifying
    @Query("""
        UPDATE notifications
        SET is_read = true, read_at = LOCALTIMESTAMP
        WHERE user_id = :userId AND is_read = false
        """)
    void markAllReadForUser(@Param("userId") UUID userId);

    @Modifying
    @Query("""
        UPDATE notifications
        SET is_read = true, read_at = LOCALTIMESTAMP
        WHERE id = :id AND user_id = :userId
        """)
    void markOneRead(@Param("id") UUID id, @Param("userId") UUID userId);

    default int markManyRead(UUID userId, Collection<UUID> ids) {
        return markManyReadArr(userId, Sql.uuids(ids));
    }

    @Modifying
    @Query("""
        UPDATE notifications
        SET is_read = true, read_at = LOCALTIMESTAMP
        WHERE user_id = :userId
          AND id = ANY(:ids)
          AND is_read = false
        """)
    int markManyReadArr(@Param("userId") UUID userId, @Param("ids") UUID[] ids);

    default int markByTypesRead(UUID userId, Collection<NotificationType> types) {
        return markByTypesReadArr(userId, Sql.names(types));
    }

    @Modifying
    @Query("""
        UPDATE notifications
        SET is_read = true, read_at = LOCALTIMESTAMP
        WHERE user_id = :userId
          AND type = ANY(:types)
          AND is_read = false
        """)
    int markByTypesReadArr(@Param("userId") UUID userId, @Param("types") String[] types);

    @Modifying
    @Query("DELETE FROM notifications WHERE id = :id AND user_id = :userId")
    int deleteOne(@Param("id") UUID id, @Param("userId") UUID userId);

    @Modifying
    @Query("DELETE FROM notifications WHERE user_id = :userId AND is_read = true")
    int deleteAllReadForUser(@Param("userId") UUID userId);

    @Modifying
    @Query("""
        DELETE FROM notifications
        WHERE user_id  = :userId
          AND actor_id = :actorId
          AND type     = :type
        """)
    void deleteByUserActorAndType(@Param("userId")  UUID userId,
                                  @Param("actorId")  UUID actorId,
                                  @Param("type")     NotificationType type);

    /**
     * Finds the most recent unread notification in a coalescing group for the
     * given user — used by the consumer to decide whether to insert a new row
     * or merge with an existing one. Returns the freshest match.
     */
    default List<Notification> findRecentUnreadInGroup(UUID userId, String groupKey, LocalDateTime since,
                                                       Pageable pageable) {
        return findRecentUnreadInGroupRows(userId, groupKey, since, Paging.limit(pageable), Paging.offset(pageable));
    }

    @Query("""
        SELECT * FROM notifications
        WHERE user_id    = :userId
          AND group_key  = :groupKey
          AND is_read    = false
          AND created_at >= :since
        ORDER BY created_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<Notification> findRecentUnreadInGroupRows(@Param("userId") UUID userId,
                                                   @Param("groupKey") String groupKey,
                                                   @Param("since") LocalDateTime since,
                                                   @Param("limit") int limit, @Param("offset") long offset);

    default Optional<Notification> findFreshestUnreadInGroup(UUID userId, String groupKey, LocalDateTime since) {
        var list = findRecentUnreadInGroup(userId, groupKey, since,
                org.springframework.data.domain.PageRequest.of(0, 1));
        return list.isEmpty() ? Optional.empty() : Optional.of(list.get(0));
    }

    /** Daily cleanup target: read notifications older than the cutoff. */
    @Modifying
    @Query("""
        DELETE FROM notifications
        WHERE is_read = true
          AND read_at IS NOT NULL
          AND read_at < :cutoff
        """)
    int deleteReadOlderThan(@Param("cutoff") LocalDateTime cutoff);

    /**
     * Bulk-delete every notification that points at a given resource — used by
     * cascade-delete on the underlying entity (post, research, question) so we
     * don't leave dangling inbox rows referencing a row that no longer exists.
     */
    @Modifying
    @Query("DELETE FROM notifications WHERE resource_id = :resourceId")
    int deleteAllByResourceId(@Param("resourceId") UUID resourceId);

    // ── Admin volume/read-rate aggregates (notifications-email.md §4).
    //    Caveat carried into the endpoint: the live write path moved to
    //    Cassandra — these aggregate the legacy PG inbox rows only.

    @Query(value = "SELECT type, COUNT(*) FROM notifications GROUP BY type ORDER BY COUNT(*) DESC",
           rowMapperClass = ObjectArrayRowMapper.class)
    java.util.List<Object[]> countGroupedByType();

    @Query(value = """
        SELECT type, COUNT(*), SUM(CASE WHEN is_read = TRUE THEN 1 ELSE 0 END)
        FROM notifications
        WHERE created_at >= :from AND created_at <= :to
        GROUP BY type ORDER BY COUNT(*) DESC
        """, rowMapperClass = ObjectArrayRowMapper.class)
    java.util.List<Object[]> volumeAndReadByTypeBetween(
            @Param("from") java.time.LocalDateTime from,
            @Param("to") java.time.LocalDateTime to);
}
