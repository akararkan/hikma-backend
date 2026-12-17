package ak.dev.nibras.app.common.jdbc;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks an {@code @Id} whose value the persistence layer produces: a random
 * UUID assigned by the application just before the INSERT, or (for numeric
 * ids) an identity column filled by PostgreSQL.
 *
 * <p>It also tells {@link NibrasJdbcRepository#save} how to read a non-null
 * id: on an {@code @AutoId} aggregate it can only mean "already stored", so
 * the save is a plain UPDATE. Aggregates <em>without</em> it carry ids the
 * caller assigns (composite keys, shared primary keys, natural keys) — there a
 * non-null id says nothing, and save checks the row first.</p>
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.FIELD)
public @interface AutoId {
}
