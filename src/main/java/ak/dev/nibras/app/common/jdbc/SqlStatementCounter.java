package ak.dev.nibras.app.common.jdbc;

import io.micrometer.core.instrument.Metrics;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicLong;

/**
 * OPT-IN SQL statement counter for performance work (perf brief §5.3: "N+1 queries: many small queries per request").
 * Off by default ({@code nibras.perf.count-sql=false}); when on it wraps the {@link DataSource} in JDK proxies that
 * count every executed statement, process-wide, and publish it as the Micrometer counter {@code db.statements}.
 * Read the counter before and after ONE request on a quiet instance to get that request's query count — unlike the
 * database-wide statistics, it is not polluted by other servers sharing the database.
 *
 * <p>It never records SQL text or parameters, so it cannot leak data; the overhead is one atomic increment per
 * statement. Batches count once per {@code executeBatch}.</p>
 */
@Component
public class SqlStatementCounter implements BeanPostProcessor {

    private static final AtomicLong COUNT = new AtomicLong();
    private final boolean enabled;

    public SqlStatementCounter(@Value("${nibras.perf.count-sql:false}") boolean enabled) {
        this.enabled = enabled;
    }

    /** Statements executed since start (only meaningful when the counter is enabled). */
    public static long count() { return COUNT.get(); }

    @Override
    public Object postProcessAfterInitialization(Object bean, String name) {
        if (!enabled || !(bean instanceof DataSource ds) || Proxy.isProxyClass(bean.getClass())) return bean;
        Metrics.gauge("db.statements", COUNT, AtomicLong::doubleValue);
        return Proxy.newProxyInstance(bean.getClass().getClassLoader(), new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    Object r = invoke(ds, method, args);
                    return r instanceof Connection c ? wrap(c, Connection.class) : r;
                });
    }

    private static Object invoke(Object target, Method m, Object[] args) throws Throwable {
        try { return m.invoke(target, args); }
        catch (InvocationTargetException e) { throw e.getCause(); }
    }

    @SuppressWarnings("unchecked")
    private static <T> T wrap(T target, Class<T> type) {
        InvocationHandler h = (proxy, method, args) -> {
            String n = method.getName();
            if (target instanceof Statement && (n.startsWith("execute")) && !n.equals("executeLargeBatch")
                    || target instanceof Statement && n.equals("executeLargeBatch")) {
                COUNT.incrementAndGet();
            }
            Object r = invoke(target, method, args);
            if (r instanceof java.sql.PreparedStatement ps && target instanceof Connection) {
                return wrapStatement(ps, method.getReturnType());
            }
            if (r instanceof Statement st && target instanceof Connection) return wrapStatement(st, method.getReturnType());
            return r;
        };
        return (T) Proxy.newProxyInstance(target.getClass().getClassLoader(), new Class<?>[]{type}, h);
    }

    @SuppressWarnings("unchecked")
    private static Object wrapStatement(Statement st, Class<?> declared) {
        Class<?> iface = java.sql.CallableStatement.class.isAssignableFrom(declared) ? java.sql.CallableStatement.class
                : java.sql.PreparedStatement.class.isAssignableFrom(declared) ? java.sql.PreparedStatement.class
                : Statement.class;
        return wrap((Statement) st, (Class<Statement>) iface);
    }
}
