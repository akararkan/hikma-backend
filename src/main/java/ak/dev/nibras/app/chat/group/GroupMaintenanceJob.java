package ak.dev.nibras.app.chat.group;

import ak.dev.nibras.app.chat.realtime.ChatRealtimeBroadcaster;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEvent;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEventType;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.chat.repository.ConversationPinRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * Housekeeping of the group rules. Every task is idempotent and bounded, so running it twice (or on two instances) is
 * harmless: expired invitations are marked, expired pins are removed and announced, the files of disappearing messages
 * are deleted, and the audit log is trimmed to its retention window (default 90 days; the log never holds content).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GroupMaintenanceJob {

    private final GroupProperties props;
    private final GroupStore store;
    private final ConversationPinRepository pinRepo;
    private final ConversationMemberRepository memberRepo;
    private final ChatRealtimeBroadcaster broadcaster;
    private final ExpiringFilesService files;

    @Scheduled(fixedDelayString = "${nibras.chat.groups.maintenance-interval-ms:300000}", initialDelayString = "60000")
    public void everyFiveMinutes() {
        if (!props.isEnabled()) return;
        try {
            int expired = store.expireInvitations();
            if (expired > 0) log.info("[GROUP] {} invitation(s) expired", expired);
            for (GroupStore.ExpiredPin p : store.expiredPins(200)) {
                if (pinRepo.deletePin(p.conversationId(), p.messageId()) > 0) {
                    broadcaster.broadcast(memberRepo.findReadableMemberIds(p.conversationId()), ChatRealtimeEvent.builder()
                            .eventType(ChatRealtimeEventType.PIN_CHANGED).conversationId(p.conversationId())
                            .messageId(p.messageId()).memberChange("UNPINNED").build());
                }
            }
            int removed = files.sweep(200);
            if (removed > 0) log.info("[GROUP] removed {} file(s) of disappearing messages", removed);
        } catch (Exception e) {
            log.warn("[GROUP] maintenance pass failed (will run again): {}", e.getMessage());
        }
    }

    @Scheduled(cron = "0 20 3 * * *")
    public void dailyAuditRetention() {
        if (!props.isEnabled()) return;
        int n = store.purgeAudit(LocalDateTime.now().minusDays(props.getAuditRetentionDays()));
        if (n > 0) log.info("[GROUP] purged {} audit row(s) older than {} days", n, props.getAuditRetentionDays());
    }
}
