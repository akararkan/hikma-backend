package ak.dev.nibras.app.cqrs;

/**
 * Handles exactly one {@link Command} type. Implement it as a Spring bean;
 * the {@link Mediator} finds it by the generic type, validates the command and
 * runs {@link #handle} inside a read-write transaction. Put authorization on
 * {@code handle} with {@code @PreAuthorize} — it is applied because the
 * mediator calls the (proxied) bean.
 */
public interface CommandHandler<C extends Command<R>, R> {

    R handle(C command);
}
