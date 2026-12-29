package ak.dev.nibras.app.chat.extras;

import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Switches and limits of the chat features added by BF1 (docs/chat/CHAT_MEDIA_LOCATION.md §"BF1 additions",
 * docs/chat/CHAT_GROUPS.md §"Events and meeting points"): view-once media, the attachment worker lane, saved
 * messages, group events / meeting points, scheduled-message limits, localized chat errors and the message re-index.
 * Bound from {@code nibras.chat.extras.*}. Every feature has its own flag (spec §14 stage 8: rollback is a flag switch).
 */
@Component
@Getter
@Setter
@ConfigurationProperties(prefix = "nibras.chat.extras")
public class ChatExtrasProperties {

    private ViewOnce viewOnce = new ViewOnce();
    private WorkerLane workerLane = new WorkerLane();
    private Saved saved = new Saved();
    private Events events = new Events();
    private Scheduled scheduled = new Scheduled();
    private Errors errors = new Errors();
    private Reindex reindex = new Reindex();

    @Getter @Setter
    public static class ViewOnce {
        private boolean enabled = true;
        /** A recipient may open it within this many days of sending; afterwards it is EXPIRED and purged. */
        private int openWindowDays = 14;
        /** Lifetime of the one URL an open hands out. Short on purpose: it is the ONLY address of the bytes. */
        private int openUrlTtlSeconds = 60;
        /** Objects move here (when the storage can move objects) — a prefix the media proxy never serves. */
        private String privatePrefix = "chat-private/";
    }

    @Getter @Setter
    public static class WorkerLane {
        /** Scan + voice normalisation run on a RabbitMQ lane instead of the API's async executor. */
        private boolean enabled = true;
        /** Concurrent jobs per instance (= consumer prefetch × consumers). */
        private int concurrency = 2;
        /** A claim older than this is taken over (a worker that died mid-job). */
        private int claimLeaseSeconds = 300;
        /** Backoff of the retry queues, in seconds, one per attempt (then FAILED). */
        private java.util.List<Integer> retryDelaysSeconds = new java.util.ArrayList<>(java.util.List.of(10, 60, 300));
        /** Broker unreachable → run the job in-process (the sweeper remains the safety net either way). */
        private boolean fallbackInProcess = true;
    }

    @Getter @Setter
    public static class Saved {
        private boolean enabled = true;
    }

    @Getter @Setter
    public static class Events {
        private boolean enabled = true;
        /** Upcoming (not ended, not cancelled) events per group. */
        private int maxActivePerGroup = 20;
        private int titleMaxChars = 120;
        private int descriptionMaxChars = 1000;
        /** Allowed reminder offsets in minutes (0 = no reminder). */
        private java.util.List<Integer> reminderMinutes = new java.util.ArrayList<>(java.util.List.of(0, 10, 30, 60, 1440));
        private int defaultReminderMinutes = 30;
        /** An event may be scheduled at most this far ahead. */
        private int maxDaysAhead = 365;
        /** How often the reminder sweep runs. */
        private int reminderSweepSeconds = 60;
    }

    @Getter @Setter
    public static class Scheduled {
        private int maxPendingPerUser = 100;
        private int maxDaysAhead = 365;
    }

    @Getter @Setter
    public static class Errors {
        /** Translate the message text of chat/group error responses (error codes never change). */
        private boolean localize = true;
    }

    @Getter @Setter
    public static class Reindex {
        private int batchSize = 200;
        /** Default throttle of a re-index job (messages per second). */
        private int defaultPerSecond = 50;
    }

    @PostConstruct
    void validate() {
        if (viewOnce.openWindowDays < 1) throw new IllegalStateException("nibras.chat.extras.view-once.open-window-days must be ≥ 1");
        if (viewOnce.openUrlTtlSeconds < 10 || viewOnce.openUrlTtlSeconds > 600) {
            throw new IllegalStateException("nibras.chat.extras.view-once.open-url-ttl-seconds must be 10..600");
        }
        if (viewOnce.privatePrefix == null || !viewOnce.privatePrefix.endsWith("/") || viewOnce.privatePrefix.length() < 2) {
            throw new IllegalStateException("nibras.chat.extras.view-once.private-prefix must end with '/'");
        }
        if (workerLane.concurrency < 1) throw new IllegalStateException("nibras.chat.extras.worker-lane.concurrency must be ≥ 1");
        if (workerLane.retryDelaysSeconds.isEmpty() || workerLane.retryDelaysSeconds.stream().anyMatch(d -> d == null || d < 1)) {
            throw new IllegalStateException("nibras.chat.extras.worker-lane.retry-delays-seconds must be positive and non-empty");
        }
        if (!events.reminderMinutes.contains(events.defaultReminderMinutes)) {
            throw new IllegalStateException("nibras.chat.extras.events.default-reminder-minutes must be one of reminder-minutes");
        }
        if (scheduled.maxPendingPerUser < 1 || scheduled.maxDaysAhead < 1) {
            throw new IllegalStateException("nibras.chat.extras.scheduled limits must be ≥ 1");
        }
        if (reindex.batchSize < 1 || reindex.defaultPerSecond < 1) {
            throw new IllegalStateException("nibras.chat.extras.reindex values must be ≥ 1");
        }
    }
}
