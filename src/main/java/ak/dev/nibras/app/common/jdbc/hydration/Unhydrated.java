package ak.dev.nibras.app.common.jdbc.hydration;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * On a repository method: return the aggregates as bare rows, without running
 * their {@link AggregateHydrator}. For callers that only need columns of the
 * row itself (ids, counters, status) — it saves the relation queries.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Unhydrated {
}
