package ak.dev.nibras.golden;

import org.springframework.beans.factory.config.BeanPostProcessor;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Counts the SQL statements the application sends: wraps the context's
 * {@link DataSource} so every {@code execute*} call on a statement is counted
 * (a JDBC batch counts once — it is one round trip). Import it into a test with
 * {@code @Import(SqlCounter.class)} and read {@link #STATEMENTS}.
 */
public class SqlCounter implements BeanPostProcessor {

    public static final AtomicLong STATEMENTS = new AtomicLong();

    /** When non-null, the text of every statement is appended here (see {@link #startTrace}). */
    private static volatile java.util.List<String> trace;

    public static void startTrace() {
        trace = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
    }

    public static java.util.List<String> stopTrace() {
        java.util.List<String> out = trace;
        trace = null;
        return out == null ? java.util.List.of() : new java.util.ArrayList<>(out);
    }

    private static final ClassLoader LOADER = SqlCounter.class.getClassLoader();

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (!(bean instanceof DataSource target)) return bean;
        return Proxy.newProxyInstance(LOADER, new Class<?>[]{DataSource.class}, (proxy, method, args) -> {
            Object result = call(target, method, args);
            return result instanceof Connection connection ? counting(connection) : result;
        });
    }

    private static Connection counting(Connection target) {
        return (Connection) Proxy.newProxyInstance(LOADER, new Class<?>[]{Connection.class}, (proxy, method, args) -> {
            Object result = call(target, method, args);
            if (!(result instanceof Statement statement)) return result;
            String sql = args != null && args.length > 0 && args[0] instanceof String text ? text : null;
            return counting(statement, method.getReturnType(), sql);
        });
    }

    private static Object counting(Statement target, Class<?> type, String preparedSql) {
        return Proxy.newProxyInstance(LOADER, new Class<?>[]{type}, (proxy, method, args) -> {
            if (method.getName().startsWith("execute")) {
                STATEMENTS.incrementAndGet();
                java.util.List<String> sink = trace;
                if (sink != null) {
                    String sql = args != null && args.length > 0 && args[0] instanceof String text ? text : preparedSql;
                    sink.add(sql == null ? "?" : sql.replaceAll("\\s+", " ").trim());
                }
            }
            return call(target, method, args);
        });
    }

    private static Object call(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
