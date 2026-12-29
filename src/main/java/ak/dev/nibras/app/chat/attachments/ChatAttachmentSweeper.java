package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.media.event.MediaEventPublisher;
import ak.dev.nibras.app.research.service.S3StorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/**
 * Housekeeping for the attachment life cycle: re-drives PROCESSING rows whose worker vanished, abandons uploads
 * that never completed, and removes the stored object of deleted attachments after the safety delay.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ChatAttachmentSweeper {

    private final ChatAttachmentStore store;
    private final ChatMediaProperties props;
    private final ChatAttachmentProcessor processor;
    private final S3StorageService storage;
    private final MediaEventPublisher mediaEvents;

    @Scheduled(fixedDelay = 60_000L, initialDelay = 90_000L)
    public void tick() {
        if (!props.getFlags().isAttachments()) return;
        try { sweepStuck(); sweepAbandoned(); expireDue(); purgeDue(); }
        catch (RuntimeException e) { log.warn("[CHAT-ATT] sweep failed: {}", e.toString()); }
    }

    int sweepStuck() {
        Instant cutoff = Instant.now().minus(Duration.ofMinutes(props.getAttachments().getProcessingStuckMinutes()));
        int n = 0;
        for (ChatAttachment a : store.findStuckProcessing(cutoff, 50)) {
            int attempts = store.bumpAttempts(a.id());
            if (attempts >= props.getAttachments().getProcessingMaxAttempts()) store.markFailed(a.id(), "PROCESSING_TIMEOUT");
            else processor.processAsync(a.id());
            n++;
        }
        return n;
    }

    int sweepAbandoned() {
        Instant cutoff = Instant.now().minus(Duration.ofHours(props.getAttachments().getAbandonedAfterHours()));
        int n = 0;
        for (ChatAttachment a : store.findAbandonedUploads(cutoff, 100)) {
            if (store.markDeleted(a.id(), Instant.now())) n++;
        }
        return n;
    }

    /** Disappearing messages (§2.4, §7.3): the stored file goes with the message, after the safety delay. */
    int expireDue() {
        int n = 0;
        Instant purgeAt = Instant.now().plus(Duration.ofMinutes(props.getAttachments().getPurgeDelayMinutes()));
        for (ChatAttachment a : store.findExpired(Instant.now(), 100)) {
            if (store.markDeleted(a.id(), purgeAt)) n++;
        }
        return n;
    }

    int purgeDue() {
        int n = 0;
        for (ChatAttachment a : store.findDuePurge(Instant.now(), 100)) {
            try {
                if (a.storageKey() != null && store.countOtherLiveReferences(a.storageKey(), a.id()) > 0) {
                    store.clearStorage(a.id());                    // another (forwarded) row still uses the object: keep it
                    continue;
                }
                if (a.assetId() != null) mediaEvents.publishDeleteAsset(a.assetId());
                else if (a.storageKey() != null) storage.delete(a.storageKey());
                store.clearStorage(a.id());
                n++;
            } catch (RuntimeException e) {
                log.warn("[CHAT-ATT] purge of {} failed (will retry): {}", a.id(), e.toString());
            }
        }
        return n;
    }
}
