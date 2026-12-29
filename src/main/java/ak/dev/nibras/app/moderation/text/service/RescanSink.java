package ak.dev.nibras.app.moderation.text.service;

import java.util.UUID;

/** Where "check this item again later" goes: the {@code modtext.rescan} queue. Never throws. */
@FunctionalInterface
public interface RescanSink {
    void request(String entityType, String entityRef, UUID decisionId);
}
