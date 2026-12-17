package ak.dev.nibras.app.common.jdbc.hydration;

/** An aggregate whose relations are read on first use — see {@link LazyRelations}. */
public interface LazyOwner<O> {

    /** Called for a row just read: none of its relations is loaded yet, each can be. */
    void lazy(LazyRelations<O> relations);

    /** The pending relations of this row, or {@code null} for an object that was not read from the database. */
    LazyRelations<O> lazy();
}
