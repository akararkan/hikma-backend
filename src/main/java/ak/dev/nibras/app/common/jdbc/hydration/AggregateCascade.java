package ak.dev.nibras.app.common.jdbc.hydration;

/**
 * Writes the rows an aggregate owns when the aggregate itself is saved — the
 * explicit replacement for an ORM's {@code cascade = ALL, orphanRemoval = true}.
 *
 * <p>The owner's repository saves exactly its own row. Where the code edits a
 * list of owned rows in memory and then saves the owner (profile → links,
 * contacts, …), a cascade bean brings those tables in line right after:
 * inserts the new rows, updates the kept ones, deletes the removed ones.</p>
 *
 * <p>Runs automatically after {@code save / saveAll / insert / update} on the
 * owner's repository (see {@link HydratingRepositoryFactoryBean}).</p>
 */
public interface AggregateCascade<T> {

    /** The owning aggregate type. */
    Class<T> type();

    /** Called once the owner's row is written; its id is set. */
    void afterSave(T aggregate);
}
