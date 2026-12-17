package ak.dev.nibras.app.chat.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Sql;
import org.springframework.data.jdbc.repository.query.Query;
import ak.dev.nibras.app.chat.entity.ChatUserSettings;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

@Repository
public interface ChatUserSettingsRepository extends JdbcRepo<ChatUserSettings, UUID> {

    /** Of these users, those who have turned read receipts OFF (missing row = default ON). */
    default List<UUID> findReceiptDisabledAmong(Collection<UUID> ids) {
        return findReceiptDisabledAmongArr(Sql.uuids(ids));
    }

    @Query("SELECT user_id FROM chat_user_settings WHERE user_id = ANY(:ids) AND read_receipts_enabled = false")
    List<UUID> findReceiptDisabledAmongArr(@Param("ids") UUID[] ids);

    /** Of these users, those who have hidden their last-seen (missing row = default visible). */
    default List<UUID> findLastSeenHiddenAmong(Collection<UUID> ids) {
        return findLastSeenHiddenAmongArr(Sql.uuids(ids));
    }

    @Query("SELECT user_id FROM chat_user_settings WHERE user_id = ANY(:ids) AND last_seen_visible = false")
    List<UUID> findLastSeenHiddenAmongArr(@Param("ids") UUID[] ids);
}
