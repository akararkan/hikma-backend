package ak.dev.nibras.app.common.jdbc;

import org.springframework.data.annotation.Id;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Per-class lifecycle metadata of an aggregate: its {@link AutoId} policy and
 * its {@link BeforeInsert} / {@link BeforeUpdate} hooks. Resolved once per
 * class and cached; hooks of a superclass run before those of a subclass.
 */
final class EntityLifecycle {

    private record Meta(Field uuidToGenerate, boolean autoId, List<Method> beforeInsert, List<Method> beforeUpdate) { }

    private static final ClassValue<Meta> META = new ClassValue<>() {
        @Override
        protected Meta computeValue(Class<?> type) {
            List<Class<?>> hierarchy = new ArrayList<>();
            for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) hierarchy.add(0, c);

            Field uuidToGenerate = null;
            boolean autoId = false;
            List<Method> inserts = new ArrayList<>();
            List<Method> updates = new ArrayList<>();
            for (Class<?> c : hierarchy) {
                for (Field f : c.getDeclaredFields()) {
                    if (f.isAnnotationPresent(Id.class) && f.isAnnotationPresent(AutoId.class)) {
                        autoId = true;
                        if (f.getType() == UUID.class) {
                            f.setAccessible(true);
                            uuidToGenerate = f;
                        }
                    }
                }
                for (Method m : c.getDeclaredMethods()) {
                    collect(m, BeforeInsert.class, inserts);
                    collect(m, BeforeUpdate.class, updates);
                }
            }
            return new Meta(uuidToGenerate, autoId, List.copyOf(inserts), List.copyOf(updates));
        }
    };

    private EntityLifecycle() { }

    private static void collect(Method m, Class<? extends Annotation> marker, List<Method> into) {
        if (!m.isAnnotationPresent(marker)) return;
        if (m.getParameterCount() != 0) {
            throw new IllegalStateException("@" + marker.getSimpleName() + " method must take no arguments: " + m);
        }
        m.setAccessible(true);
        into.add(m);
    }

    /** True when the aggregate's id is produced by the persistence layer. */
    static boolean hasAutoId(Class<?> type) {
        return META.get(type).autoId();
    }

    static void beforeInsert(Object aggregate) {
        Meta meta = META.get(aggregate.getClass());
        Field id = meta.uuidToGenerate();
        if (id != null) {
            try {
                if (id.get(aggregate) == null) id.set(aggregate, UUID.randomUUID());
            } catch (IllegalAccessException e) {
                throw new IllegalStateException("Cannot assign id on " + aggregate.getClass().getName(), e);
            }
        }
        run(meta.beforeInsert(), aggregate);
    }

    static void beforeUpdate(Object aggregate) {
        run(META.get(aggregate.getClass()).beforeUpdate(), aggregate);
    }

    private static void run(List<Method> hooks, Object aggregate) {
        for (Method hook : hooks) {
            try {
                hook.invoke(aggregate);
            } catch (InvocationTargetException e) {
                if (e.getTargetException() instanceof RuntimeException re) throw re;
                throw new IllegalStateException("Lifecycle hook failed: " + hook, e.getTargetException());
            } catch (IllegalAccessException e) {
                throw new IllegalStateException("Lifecycle hook not accessible: " + hook, e);
            }
        }
    }
}
