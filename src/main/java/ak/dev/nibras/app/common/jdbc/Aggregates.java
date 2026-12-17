package ak.dev.nibras.app.common.jdbc;

import ak.dev.nibras.app.common.jdbc.hydration.LazyOwner;
import ak.dev.nibras.app.common.jdbc.hydration.LazyRelations;
import org.springframework.beans.BeanUtils;
import org.springframework.data.annotation.Transient;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Helpers for aggregates held in memory. */
public final class Aggregates {

    private Aggregates() { }

    private static final Map<Class<?>, String[]> RELATIONS = new ConcurrentHashMap<>();

    /**
     * Brings {@code target} up to date with a row just re-read ({@code fresh}) — what
     * the code does after an atomic {@code UPDATE … SET counter = counter + 1}.
     * Columns are copied; relations are not read at all, they simply become
     * "not loaded" again so the next access sees the stored state.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static <T> void refresh(T target, T fresh) {
        BeanUtils.copyProperties(fresh, target, relationsOf(target.getClass()));
        if (target instanceof LazyOwner owner && fresh instanceof LazyOwner source && source.lazy() != null) {
            LazyRelations relations = source.lazy();
            owner.lazy(relations.forOwners(List.of(target)));
        }
    }

    /** Names of the properties that are not columns ({@code @Transient}), per aggregate type. */
    private static String[] relationsOf(Class<?> type) {
        return RELATIONS.computeIfAbsent(type, t -> {
            List<String> names = new ArrayList<>();
            for (Class<?> c = t; c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field field : c.getDeclaredFields()) {
                    if (field.isAnnotationPresent(Transient.class)) names.add(field.getName());
                }
            }
            return names.toArray(String[]::new);
        });
    }
}
