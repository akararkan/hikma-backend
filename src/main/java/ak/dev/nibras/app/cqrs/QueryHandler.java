package ak.dev.nibras.app.cqrs;

/**
 * Handles exactly one {@link Query} type. Runs in a read-only transaction
 * unless the handler itself needs to write (then mark {@code handle} with
 * {@code @Transactional}).
 */
public interface QueryHandler<Q extends Query<R>, R> {

    R handle(Q query);
}
