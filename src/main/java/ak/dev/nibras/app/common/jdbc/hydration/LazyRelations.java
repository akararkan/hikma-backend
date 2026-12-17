package ak.dev.nibras.app.common.jdbc.hydration;

import java.util.Collection;
import java.util.List;

/**
 * The relations of one result set, read on first use.
 *
 * <p>A repository read attaches one instance to every row it returned
 * ({@link LazyOwner#lazy(LazyRelations)}). Nothing is queried at that point.
 * When any of those rows is first asked for a relation — {@code getTags()},
 * {@code getAuthor()} — that relation is read for <em>all</em> rows of the
 * result set in a single query and handed to each of them. A page of twenty
 * cards therefore costs one query per relation the cards actually show, and a
 * request that only needs the row (an ownership check, a counter) costs none.</p>
 *
 * <p>Relations are numbered with bit flags declared on the aggregate
 * ({@code Research.REL_TAGS}, …). The loader fills rows through their
 * {@code fill…} methods, which leave alone anything the caller has already
 * assigned.</p>
 */
public final class LazyRelations<O> {

    /** Reads one relation for the given rows and hands it to each of them. */
    @FunctionalInterface
    public interface Loader<O> {
        void load(int relation, List<O> owners);
    }

    private final List<O> owners;
    private final Loader<O> loader;
    private int loaded;

    public LazyRelations(Collection<? extends O> owners, Loader<O> loader) {
        this.owners = List.copyOf(owners);
        this.loader = loader;
    }

    /** Reads {@code relation} for the whole result set, once. */
    public synchronized void load(int relation) {
        if ((loaded & relation) != 0) return;
        loaded |= relation;
        loader.load(relation, owners);
    }

    /** The same relations for other rows — used when a row is re-read into an object already in hand. */
    public LazyRelations<O> forOwners(Collection<? extends O> others) {
        return new LazyRelations<>(others, loader);
    }
}
