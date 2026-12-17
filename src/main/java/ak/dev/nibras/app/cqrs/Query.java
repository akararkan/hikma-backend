package ak.dev.nibras.app.cqrs;

/** A request that only reads state. {@code R} is the result (usually a DTO). */
public interface Query<R> {
}
