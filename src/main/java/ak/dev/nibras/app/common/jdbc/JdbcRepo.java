package ak.dev.nibras.app.common.jdbc;

import java.util.List;

import org.springframework.data.repository.ListCrudRepository;
import org.springframework.data.repository.ListPagingAndSortingRepository;
import org.springframework.data.repository.NoRepositoryBean;

/**
 * Base interface of every relational repository in Nibras (Spring Data JDBC —
 * no ORM session and no dirty checking: what you load is a plain object, and
 * nothing is written until you call a method here). Relations of an aggregate
 * are read on first use, for the whole result set at once — see
 * {@code hydration.LazyRelations}.
 *
 * <p>{@link #save} keeps the meaning it had under JPA so call sites did not
 * have to change: it inserts a new aggregate and updates a stored one (see
 * {@link NibrasJdbcRepository}). When the caller already knows which of the
 * two it is, {@link #insert} and {@link #update} skip the decision — and, for
 * caller-assigned ids, the existence check that comes with it.</p>
 */
@NoRepositoryBean
public interface JdbcRepo<T, ID> extends ListCrudRepository<T, ID>, ListPagingAndSortingRepository<T, ID> {

    /** INSERT, no questions asked. Fails with a duplicate-key error if the row exists. */
    <S extends T> S insert(S aggregate);

    /** UPDATE, no questions asked. Fails if the row does not exist. */
    <S extends T> S update(S aggregate);

    /** {@link #insert} for many rows of one aggregate, sent as a single JDBC batch. */
    <S extends T> List<S> insertAll(Iterable<S> aggregates);

    /** {@link #update} for many rows of one aggregate, sent as a single JDBC batch. */
    <S extends T> List<S> updateAll(Iterable<S> aggregates);
}
