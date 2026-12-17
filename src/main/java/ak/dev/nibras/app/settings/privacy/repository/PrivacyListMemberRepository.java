package ak.dev.nibras.app.settings.privacy.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.settings.privacy.entity.PrivacyListMember;
import ak.dev.nibras.app.settings.privacy.entity.PrivacyListMember.PrivacyListMemberId;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface PrivacyListMemberRepository
        extends JdbcRepo<PrivacyListMember, PrivacyListMemberId> {

    @Query("SELECT EXISTS (SELECT 1 FROM privacy_list_members WHERE list_id = :listId AND member_id = :memberId)")
        boolean existsByIdListIdAndIdMemberId(@Param("listId") UUID listId, @Param("memberId") UUID memberId);

    @Query("SELECT member_id FROM privacy_list_members WHERE list_id = :listId")
        List<UUID> findMemberIds(@Param("listId") UUID listId);

    /**
     * True when {@code memberId} belongs to at least one CUSTOM privacy list
     * owned by {@code ownerId}. Backs the CUSTOM visibility policy.
     */
    @Query("""
            SELECT EXISTS (
                SELECT 1 FROM privacy_list_members m
                JOIN privacy_lists l ON l.id = m.list_id
                WHERE l.owner_id = :ownerId
                  AND l.type = 'CUSTOM'
                  AND m.member_id = :memberId)
            """)
        boolean isInAnyCustomList(@Param("ownerId") UUID ownerId, @Param("memberId") UUID memberId);

    @Modifying
        @Query("DELETE FROM privacy_list_members WHERE list_id = :listId")
        void deleteAllByListId(@Param("listId") UUID listId);
}
