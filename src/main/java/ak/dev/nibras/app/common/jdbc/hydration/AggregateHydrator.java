package ak.dev.nibras.app.common.jdbc.hydration;

import java.util.Collection;

/**
 * Fills the in-memory relations of freshly loaded aggregates — the explicit,
 * batched replacement for an ORM's lazy loading.
 *
 * <p>Spring Data JDBC loads exactly the row. An aggregate that still wants to
 * expose related objects (a research and its author, its tags, …) declares them
 * as {@code @Transient} fields, and a hydrator bean loads them for a whole
 * result set at once: one query per relation, however many rows came back — so
 * a page of 20 costs the same handful of queries as a single row, and nothing
 * is ever loaded one row at a time.</p>
 *
 * <p>Hydrators run automatically for every aggregate a repository returns
 * (see {@link HydratingRepositoryFactoryBean}); a repository method opts out
 * with {@link Unhydrated}.</p>
 */
public interface AggregateHydrator<T> {

    /** The aggregate type this hydrator completes. */
    Class<T> type();

    /** Loads the relations of all given aggregates (never empty) in bulk. */
    void hydrate(Collection<T> aggregates);
}
