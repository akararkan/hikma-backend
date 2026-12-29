package ak.dev.nibras.app.cqrs.flex;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.RequestMethod;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * FlexAPI: put this on a {@code Command} / {@code Query} record and the REST
 * endpoint exists — no controller to write. The request object is built from
 * (lowest → highest precedence) the JSON body, the query string and the path
 * variables, validated, executed through the {@code Mediator} and the result
 * is written back as JSON.
 *
 * <pre>{@code
 * @FlexEndpoint(method = RequestMethod.DELETE, path = "/api/v1/things/{id}", status = HttpStatus.NO_CONTENT)
 * public record DeleteThingCommand(@CurrentUser UUID userId, UUID id) implements Command<Void> { }
 * }</pre>
 *
 * Record components annotated {@link CurrentUser} are filled from the
 * authenticated principal and can never be supplied by the client.
 * Authorization belongs on the handler ({@code @PreAuthorize}).
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface FlexEndpoint {

    RequestMethod method();

    /** Spring path pattern, e.g. {@code /api/v1/things/{id}}. */
    String path();

    /** Success status; {@code NO_CONTENT} sends an empty body. */
    HttpStatus status() default HttpStatus.OK;

    /**
     * Sensitive action: the caller must have re-entered their password within
     * the step-up window ({@code POST /api/v1/security/step-up}), exactly like
     * controller methods annotated {@code @RequiresStepUp}.
     */
    boolean stepUp() default false;
}
