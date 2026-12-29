package ak.dev.nibras.app.chat.location;

import ak.dev.nibras.app.chat.attachments.ChatMediaProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Ends expired shares and shares whose sender is no longer allowed (block, removal) — within one sweep interval. */
@Slf4j
@Component
@RequiredArgsConstructor
public class LiveLocationSweeper {

    private final LiveLocationService live;
    private final ChatMediaProperties props;

    @Scheduled(fixedDelayString = "${nibras.chat.media.location.sweep-seconds:30}000", initialDelay = 45_000L)
    public void tick() {
        if (!props.getFlags().isLiveLocation()) return;
        try {
            int n = live.sweep();
            if (n > 0) log.debug("[CHAT-LIVE] sweep ended {} share(s)", n);
        } catch (RuntimeException e) {
            log.warn("[CHAT-LIVE] sweep failed: {}", e.toString());
        }
    }
}
