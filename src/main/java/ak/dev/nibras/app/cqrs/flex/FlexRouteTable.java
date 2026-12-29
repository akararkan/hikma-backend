package ak.dev.nibras.app.cqrs.flex;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Lookup of the FlexAPI routes registered at startup, keyed by "METHOD pattern". */
@Component
public class FlexRouteTable {

    public record Route(String httpMethod, String pattern, Class<?> type, HttpStatus status, boolean stepUp) { }

    private final Map<String, Route> routes = new ConcurrentHashMap<>();

    void add(Route route) {
        Route previous = routes.putIfAbsent(key(route.httpMethod(), route.pattern()), route);
        if (previous != null) {
            throw new IllegalStateException("Duplicate FlexAPI route " + route.httpMethod() + " " + route.pattern()
                    + " (" + previous.type().getName() + " and " + route.type().getName() + ")");
        }
    }

    Route find(String httpMethod, String pattern) {
        return routes.get(key(httpMethod, pattern));
    }

    public Collection<Route> all() {
        return routes.values();
    }

    private static String key(String method, String pattern) {
        return method + " " + pattern;
    }
}
