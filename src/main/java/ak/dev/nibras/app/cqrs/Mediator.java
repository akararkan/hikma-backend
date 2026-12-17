package ak.dev.nibras.app.cqrs;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validator;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.ApplicationContext;
import org.springframework.core.ResolvableType;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * The single entry point for running commands and queries.
 *
 * <ul>
 *   <li>resolves the handler by the request's class (built once at startup,
 *       duplicate handlers fail the boot);</li>
 *   <li>validates the request with Bean Validation — violations surface as a
 *       {@link ConstraintViolationException}, which the global exception
 *       handler turns into a 400 {@code VALIDATION_FAILED} response;</li>
 *   <li>runs commands in a read-write transaction and queries in a read-only
 *       one.</li>
 * </ul>
 */
@Component
public class Mediator implements SmartInitializingSingleton {

    private final ApplicationContext context;
    private final Validator validator;
    private final TransactionTemplate writeTx;
    private final TransactionTemplate readTx;

    private final Map<Class<?>, CommandHandler<?, ?>> commandHandlers = new HashMap<>();
    private final Map<Class<?>, QueryHandler<?, ?>> queryHandlers = new HashMap<>();

    public Mediator(ApplicationContext context, Validator validator, PlatformTransactionManager tm) {
        this.context = context;
        this.validator = validator;
        this.writeTx = new TransactionTemplate(tm);
        this.readTx = new TransactionTemplate(tm);
        this.readTx.setReadOnly(true);
    }

    @Override
    public void afterSingletonsInstantiated() {
        context.getBeansOfType(CommandHandler.class).values()
                .forEach(h -> register(commandHandlers, h, CommandHandler.class));
        context.getBeansOfType(QueryHandler.class).values()
                .forEach(h -> register(queryHandlers, h, QueryHandler.class));
    }

    private static <H> void register(Map<Class<?>, H> into, H handler, Class<?> handlerType) {
        Class<?> target = AopUtils.getTargetClass(handler);
        Class<?> requestType = ResolvableType.forClass(target).as(handlerType).getGeneric(0).resolve();
        if (requestType == null) {
            throw new IllegalStateException("Cannot resolve the request type of handler " + target.getName());
        }
        H previous = into.put(requestType, handler);
        if (previous != null) {
            throw new IllegalStateException("More than one handler for " + requestType.getName());
        }
    }

    @SuppressWarnings("unchecked")
    public <R> R send(Command<R> command) {
        CommandHandler<Command<R>, R> handler =
                (CommandHandler<Command<R>, R>) commandHandlers.get(command.getClass());
        if (handler == null) throw new IllegalStateException("No handler for " + command.getClass().getName());
        validate(command);
        return writeTx.execute(status -> handler.handle(command));
    }

    @SuppressWarnings("unchecked")
    public <R> R ask(Query<R> query) {
        QueryHandler<Query<R>, R> handler =
                (QueryHandler<Query<R>, R>) queryHandlers.get(query.getClass());
        if (handler == null) throw new IllegalStateException("No handler for " + query.getClass().getName());
        validate(query);
        return readTx.execute(status -> handler.handle(query));
    }

    private void validate(Object request) {
        Set<ConstraintViolation<Object>> violations = validator.validate(request);
        if (!violations.isEmpty()) throw new ConstraintViolationException(violations);
    }
}
