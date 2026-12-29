package ak.dev.nibras.app.cqrs.flex;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a {@code UUID} record component of a FlexAPI request as "the id of the
 * authenticated user". Any client-supplied value is overwritten. An
 * unauthenticated call is rejected with 401 before the handler runs — unless
 * {@code required = false}, in which case the component is {@code null} for an
 * anonymous caller (public endpoints that personalise when signed in).
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.RECORD_COMPONENT, ElementType.PARAMETER, ElementType.FIELD})
public @interface CurrentUser {

    /** {@code false}: anonymous callers are let through with a {@code null} id. */
    boolean required() default true;
}
