package ak.dev.nibras.app.moderation.workflow;

/**
 * Master switch of the quarantine workflow ({@code nibras.moderation.workflow.mode}).
 *
 * <ul>
 *   <li>{@link #OFF} — nothing happens; every existing code path behaves exactly as before. This is the default and the rollback.</li>
 *   <li>{@link #SHADOW} — assets are enrolled, scanned and decided, every step is recorded, but NOTHING is hidden
 *       and no human queue is filled: a dry run that shows what ENFORCE would do.</li>
 *   <li>{@link #ENFORCE} — new uploads are private until the workflow approves them.</li>
 * </ul>
 */
public enum WorkflowMode {
    OFF, SHADOW, ENFORCE;

    /** Does the workflow do anything at all (enrol, scan, record)? */
    public boolean active() { return this != OFF; }

    /** Does the workflow change visibility? */
    public boolean enforcing() { return this == ENFORCE; }
}
