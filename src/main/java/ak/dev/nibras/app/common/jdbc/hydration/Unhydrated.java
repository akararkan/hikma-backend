package ak.dev.nibras.app.common.jdbc.hydration;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * On a repository method: return the aggregates as bare rows, without handing
 * them to their {@link AggregateHydrator}. Their relations stay as a new
 * object's would be (empty lists, no author). Used by the hydrators themselves
 * for rows they are about to wire up by hand.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Unhydrated {
}
