package ak.dev.nibras.app.admin.notification;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

public interface PlatformAnnouncementRepository extends JdbcRepo<PlatformAnnouncement, UUID> {

    /** All announcements, newest first. */
    default Page<PlatformAnnouncement> browse(Pageable pageable) {
        return Paging.of(pageable, browseRows(Paging.limit(pageable), Paging.offset(pageable)), this::count);
    }

    @Query("""
        SELECT * FROM platform_announcements
        ORDER BY created_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<PlatformAnnouncement> browseRows(@Param("limit") int limit, @Param("offset") long offset);

    /** Scheduled announcements whose fire time has arrived (minute sweep). */
    @Query("""
        SELECT * FROM platform_announcements
        WHERE status = 'SCHEDULED'
          AND scheduled_at <= :now
        ORDER BY scheduled_at ASC
        """)
    List<PlatformAnnouncement> dueScheduled(@Param("now") LocalDateTime now);
}
