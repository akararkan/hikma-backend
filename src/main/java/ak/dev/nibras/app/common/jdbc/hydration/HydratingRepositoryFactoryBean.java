package ak.dev.nibras.app.common.jdbc.hydration;

import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.data.jdbc.repository.support.JdbcRepositoryFactoryBean;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.core.support.RepositoryFactorySupport;

import java.io.Serializable;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Repository factory that hydrates what repositories return: after any read
 * method, the aggregates in the result are handed — grouped by type, as one
 * batch — to their {@link AggregateHydrator}, if one exists. After a save, the
 * aggregate's {@link AggregateCascade} (if any) writes the rows it owns.
 *
 * <p>Doing this at the repository boundary means no caller can receive an
 * aggregate whose relations are unreachable, and no relation is ever fetched
 * row by row.</p>
 */
public class HydratingRepositoryFactoryBean<T extends Repository<S, ID>, S, ID extends Serializable>
        extends JdbcRepositoryFactoryBean<T, S, ID> {

    private static final Set<String> WRITE_PREFIXES = Set.of("save", "insert", "update", "delete");

    private BeanFactory beanFactory;

    public HydratingRepositoryFactoryBean(Class<? extends T> repositoryInterface) {
        super(repositoryInterface);
    }

    @Override
    public void setBeanFactory(BeanFactory beanFactory) {
        super.setBeanFactory(beanFactory);
        this.beanFactory = beanFactory;
    }

    @Override
    protected RepositoryFactorySupport doCreateRepositoryFactory() {
        RepositoryFactorySupport factory = super.doCreateRepositoryFactory();
        HydratingInterceptor interceptor = new HydratingInterceptor(beanFactory);
        factory.addRepositoryProxyPostProcessor((proxyFactory, info) -> proxyFactory.addAdvice(interceptor));
        return factory;
    }

    static final class HydratingInterceptor implements MethodInterceptor {

        private final BeanFactory beanFactory;
        /** Resolved on first use: hydrators depend on repositories, which are still being built now. */
        private volatile Map<Class<?>, AggregateHydrator<Object>> hydrators;
        private volatile Map<Class<?>, AggregateCascade<Object>> cascades;

        HydratingInterceptor(BeanFactory beanFactory) {
            this.beanFactory = beanFactory;
        }

        @Override
        public Object invoke(MethodInvocation invocation) throws Throwable {
            Object result = invocation.proceed();
            if (result == null) return null;
            Method method = invocation.getMethod();
            if (isSave(method.getName())) {
                cascade(result);
                return result;
            }
            if (method.isAnnotationPresent(Unhydrated.class) || isWrite(method.getName())) return result;
            Map<Class<?>, AggregateHydrator<Object>> known = hydrators();
            if (known.isEmpty()) return result;

            Map<AggregateHydrator<Object>, List<Object>> batches = new LinkedHashMap<>();
            Map<Object, Boolean> seen = new IdentityHashMap<>();
            collect(result, known, batches, seen);
            batches.forEach(AggregateHydrator::hydrate);
            return result;
        }

        private static boolean isSave(String name) {
            return name.equals("save") || name.equals("saveAll") || name.equals("insert") || name.equals("update")
                    || name.equals("insertAll") || name.equals("updateAll");
        }

        /** After a save: let the cascade bean of each saved aggregate write the rows it owns. */
        private void cascade(Object saved) {
            Map<Class<?>, AggregateCascade<Object>> known = cascades();
            if (known.isEmpty()) return;
            if (saved instanceof Iterable<?> iterable) {
                for (Object aggregate : iterable) cascadeOne(aggregate, known);
            } else {
                cascadeOne(saved, known);
            }
        }

        private static void cascadeOne(Object aggregate, Map<Class<?>, AggregateCascade<Object>> known) {
            if (aggregate == null) return;
            AggregateCascade<Object> cascade = known.get(aggregate.getClass());
            if (cascade != null) cascade.afterSave(aggregate);
        }

        private static boolean isWrite(String name) {
            for (String prefix : WRITE_PREFIXES) {
                if (name.startsWith(prefix)) return true;
            }
            return false;
        }

        private static void collect(Object value, Map<Class<?>, AggregateHydrator<Object>> known,
                                    Map<AggregateHydrator<Object>, List<Object>> batches,
                                    Map<Object, Boolean> seen) {
            if (value instanceof Optional<?> optional) {
                optional.ifPresent(v -> collect(v, known, batches, seen));
            } else if (value instanceof Iterable<?> iterable) {       // List, Set, Page, Slice
                for (Object element : iterable) {
                    if (element == null) continue;
                    if (!known.containsKey(element.getClass())) return;   // homogeneous: nothing to do here
                    add(element, known, batches, seen);
                }
            } else {
                add(value, known, batches, seen);
            }
        }

        private static void add(Object aggregate, Map<Class<?>, AggregateHydrator<Object>> known,
                                Map<AggregateHydrator<Object>, List<Object>> batches,
                                Map<Object, Boolean> seen) {
            AggregateHydrator<Object> hydrator = known.get(aggregate.getClass());
            if (hydrator != null && seen.put(aggregate, Boolean.TRUE) == null) {
                batches.computeIfAbsent(hydrator, h -> new ArrayList<>()).add(aggregate);
            }
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        private Map<Class<?>, AggregateHydrator<Object>> hydrators() {
            Map<Class<?>, AggregateHydrator<Object>> resolved = hydrators;
            if (resolved == null) {
                resolved = new HashMap<>();
                if (beanFactory instanceof ListableBeanFactory listable) {
                    for (AggregateHydrator hydrator : listable.getBeansOfType(AggregateHydrator.class).values()) {
                        resolved.put(hydrator.type(), hydrator);
                    }
                }
                hydrators = resolved;
            }
            return resolved;
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        private Map<Class<?>, AggregateCascade<Object>> cascades() {
            Map<Class<?>, AggregateCascade<Object>> resolved = cascades;
            if (resolved == null) {
                resolved = new HashMap<>();
                if (beanFactory instanceof ListableBeanFactory listable) {
                    for (AggregateCascade cascade : listable.getBeansOfType(AggregateCascade.class).values()) {
                        resolved.put(cascade.type(), cascade);
                    }
                }
                cascades = resolved;
            }
            return resolved;
        }
    }
}
