package ak.dev.nibras.app.common.jdbc;

import org.springframework.data.domain.Persistable;
import org.springframework.data.jdbc.core.JdbcAggregateOperations;
import org.springframework.data.jdbc.core.convert.JdbcConverter;
import org.springframework.data.jdbc.repository.support.SimpleJdbcRepository;
import org.springframework.data.mapping.PersistentEntity;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Repository base class: Spring Data JDBC's CRUD implementation plus the two
 * things the aggregates relied on under JPA.
 *
 * <ol>
 *   <li><b>Insert-or-update decision.</b> Stock Spring Data JDBC treats any
 *       non-null id as "stored" and issues an UPDATE, which fails for the many
 *       aggregates whose id the caller assigns (composite keys such as
 *       follower+following, shared keys such as {@code user_settings.user_id}).
 *       Here: a null id is new; a non-null {@link AutoId} is stored; a
 *       caller-assigned id is looked up — the same answer JPA's merge gave.</li>
 *   <li><b>Lifecycle hooks.</b> {@link BeforeInsert} / {@link BeforeUpdate}
 *       methods run, and a missing {@code @AutoId} UUID is generated, before
 *       the statement is built.</li>
 * </ol>
 */
@Transactional(readOnly = true)
public class NibrasJdbcRepository<T, ID> extends SimpleJdbcRepository<T, ID> implements JdbcRepo<T, ID> {

    private final JdbcAggregateOperations operations;
    private final PersistentEntity<T, ?> entity;
    private final boolean autoId;

    public NibrasJdbcRepository(JdbcAggregateOperations operations, PersistentEntity<T, ?> entity,
                                JdbcConverter converter) {
        super(operations, entity, converter);
        this.operations = operations;
        this.entity = entity;
        this.autoId = EntityLifecycle.hasAutoId(entity.getType());
    }

    @Override
    @Transactional
    public <S extends T> S save(S aggregate) {
        return isNew(aggregate) ? insert(aggregate) : update(aggregate);
    }

    @Override
    @Transactional
    public <S extends T> List<S> saveAll(Iterable<S> aggregates) {
        List<S> all = new ArrayList<>();
        List<S> inserts = new ArrayList<>();
        List<S> updates = new ArrayList<>();
        for (S aggregate : aggregates) {
            all.add(aggregate);
            if (isNew(aggregate)) {
                EntityLifecycle.beforeInsert(aggregate);
                inserts.add(aggregate);
            } else {
                EntityLifecycle.beforeUpdate(aggregate);
                updates.add(aggregate);
            }
        }
        // one JDBC batch per kind; map results back so the caller gets its own order
        Map<S, S> saved = new IdentityHashMap<>();
        if (!inserts.isEmpty()) pair(inserts, operations.insertAll(inserts), saved);
        if (!updates.isEmpty()) pair(updates, operations.updateAll(updates), saved);
        List<S> result = new ArrayList<>(all.size());
        for (S aggregate : all) result.add(saved.getOrDefault(aggregate, aggregate));
        return result;
    }

    @Override
    @Transactional
    public <S extends T> S insert(S aggregate) {
        EntityLifecycle.beforeInsert(aggregate);
        return operations.insert(aggregate);
    }

    @Override
    @Transactional
    public <S extends T> S update(S aggregate) {
        EntityLifecycle.beforeUpdate(aggregate);
        return operations.update(aggregate);
    }

    @Override
    @Transactional
    public <S extends T> List<S> insertAll(Iterable<S> aggregates) {
        List<S> rows = new ArrayList<>();
        for (S aggregate : aggregates) {
            EntityLifecycle.beforeInsert(aggregate);
            rows.add(aggregate);
        }
        if (rows.isEmpty()) return rows;
        List<S> stored = new ArrayList<>(rows.size());
        operations.insertAll(rows).forEach(stored::add);
        return stored;
    }

    @Override
    @Transactional
    public <S extends T> List<S> updateAll(Iterable<S> aggregates) {
        List<S> rows = new ArrayList<>();
        for (S aggregate : aggregates) {
            EntityLifecycle.beforeUpdate(aggregate);
            rows.add(aggregate);
        }
        if (rows.isEmpty()) return rows;
        List<S> stored = new ArrayList<>(rows.size());
        operations.updateAll(rows).forEach(stored::add);
        return stored;
    }

    private boolean isNew(Object aggregate) {
        if (aggregate instanceof Persistable<?> persistable) return persistable.isNew();
        Object id = entity.getIdentifierAccessor(aggregate).getIdentifier();
        if (id == null) return true;
        if (id instanceof Number n && n.longValue() == 0 && autoId) return true;
        if (autoId) return false;
        return !operations.existsById(id, entity.getType());
    }

    private static <S> void pair(List<S> sent, Iterable<S> returned, Map<S, S> into) {
        int i = 0;
        for (S result : returned) {
            if (i >= sent.size()) break;
            into.put(sent.get(i++), result);
        }
    }
}
