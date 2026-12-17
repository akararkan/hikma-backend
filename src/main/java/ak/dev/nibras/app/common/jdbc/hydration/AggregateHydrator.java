package ak.dev.nibras.app.common.jdbc.hydration;

import java.util.Collection;

/**
 * Provides the in-memory relations of freshly loaded aggregates.
 *
 * <p>Spring Data JDBC loads exactly the row. An aggregate that still wants to
 * expose related objects (a research and its author, its tags, …) declares them
 * as {@code @Transient} fields, and a hydrator bean knows how to read them for a
 * whole result set at once: one query per relation, however many rows came
 * back.</p>
 *
 * <p>The hydrators in this code base do not read anything up front. They hand
 * every row of the result set a shared {@link LazyRelations}; a relation is
 * read the first time one of the rows is asked for it. A page of 20 cards costs
 * one query per relation the cards show, a request that only needs the row
 * costs none, and nothing is ever read one row at a time.</p>
 *
 * <p>Hydrators run automatically for every aggregate a repository returns
 * (see {@link HydratingRepositoryFactoryBean}); a repository method opts out
 * with {@link Unhydrated}.</p>
 */
public interface AggregateHydrator<T> {

    /** The aggregate type this hydrator completes. */
    Class<T> type();

    /** Makes the relations of all given aggregates (never empty) available, as one result set. */
    void hydrate(Collection<T> aggregates);
}
