package ak.dev.nibras.app.chat.group;

/** What a NEW member of a group may read from before they joined (spec §7.3 "Show history to new members"). */
public enum HistoryMode {
    /** Nothing before the join point. The spec default. */
    OFF,
    /** The 50 newest messages that existed when they joined. */
    LAST_50,
    /** Everything. */
    ALL
}
