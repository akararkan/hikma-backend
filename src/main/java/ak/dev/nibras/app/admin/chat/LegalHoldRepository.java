package ak.dev.nibras.app.admin.chat;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import org.springframework.data.jdbc.repository.query.Query;
import java.util.List;
import java.util.Collection;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;

import java.util.UUID;

public interface LegalHoldRepository extends JdbcRepo<LegalHold, UUID> {

    default Page<LegalHold> browse(LegalHold.Status status, Pageable pageable) {
        return Paging.of(pageable, browseRows(status, Paging.limit(pageable), Paging.offset(pageable)), () -> browseCount(status));
    }

    @Query("""
        SELECT * FROM legal_holds
        WHERE (CAST(:status AS text) IS NULL OR status = :status)
        ORDER BY opened_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<LegalHold> browseRows(@Param("status") LegalHold.Status status,
                            @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM legal_holds WHERE (CAST(:status AS text) IS NULL OR status = :status)")
    long browseCount(@Param("status") LegalHold.Status status);

    /** Purge guard: a conversation with a hold in any of these states must not
     *  have its storage destroyed (ConversationPurgeService.beginPurge). */
    boolean existsByConversationIdAndStatusIn(java.util.UUID conversationId,
                                              java.util.Collection<LegalHold.Status> statuses);
}
