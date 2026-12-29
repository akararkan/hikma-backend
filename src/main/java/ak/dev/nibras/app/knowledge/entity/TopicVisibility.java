package ak.dev.nibras.app.knowledge.entity;

/** Whether an approved topic appears in public lists and pickers. */
public enum TopicVisibility {
    PUBLIC,
    /** Kept out of lists and pickers; content already filed under it stays filed. */
    HIDDEN
}
