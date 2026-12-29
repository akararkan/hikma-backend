package ak.dev.nibras.app.settings.safety.sanction;

/** What a sanction does to an account. */
public enum SanctionType {
    /** On the record and sent to the member; changes nothing else. */
    WARNING(false),
    /** For a period: may read, react, follow and message-read, but not publish or send anything. */
    POSTING_RESTRICTION(true),
    /** For a period: cannot sign in or use the account at all. */
    SUSPENSION(true),
    /** Permanent suspension. */
    BAN(false);

    private final boolean needsDuration;

    SanctionType(boolean needsDuration) {
        this.needsDuration = needsDuration;
    }

    public boolean needsDuration() {
        return needsDuration;
    }

    /** Takes the account off the platform (the member is signed out everywhere). */
    public boolean removesAccess() {
        return this == SUSPENSION || this == BAN;
    }
}
