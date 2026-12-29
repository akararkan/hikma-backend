package ak.dev.nibras.app.knowledge.entity;

/** Where a topic is in the approval workflow. */
public enum TopicStatus {
    /** Proposed by a member, waiting for an admin. Not selectable, not listed publicly. */
    PENDING,
    /** Usable everywhere (subject to {@link TopicVisibility}). */
    APPROVED,
    /** Declined by an admin; kept so the proposer can read the reason. */
    REJECTED
}
