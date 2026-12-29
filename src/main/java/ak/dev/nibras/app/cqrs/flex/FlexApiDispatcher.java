package ak.dev.nibras.app.cqrs.flex;

import ak.dev.nibras.app.cqrs.Command;
import ak.dev.nibras.app.cqrs.Mediator;
import ak.dev.nibras.app.cqrs.Query;
import ak.dev.nibras.app.user.entity.User;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerMapping;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.util.Map;
import java.util.UUID;

/**
 * The one request handler behind every {@link FlexEndpoint}. It looks up which
 * command/query the matched route stands for, assembles the record from the
 * request, runs it through the {@link Mediator} and renders the result.
 */
@Component
@RequiredArgsConstructor
public class FlexApiDispatcher {

    /** The method registered as the Spring MVC handler for every flex route. */
    static final Method DISPATCH_METHOD;

    static {
        try {
            DISPATCH_METHOD = FlexApiDispatcher.class.getMethod("dispatch", HttpServletRequest.class);
        } catch (NoSuchMethodException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final Mediator mediator;
    private final ObjectMapper objectMapper;
    private final FlexRouteTable routes;
    private final ak.dev.nibras.app.security.stepup.StepUpService stepUpService;

    public ResponseEntity<Object> dispatch(HttpServletRequest request) throws IOException {
        String pattern = (String) request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        FlexRouteTable.Route route = routes.find(request.getMethod(), pattern);
        if (route == null) throw new IllegalStateException("No FlexAPI route for " + request.getMethod() + " " + pattern);
        if (route.stepUp()) stepUpService.requireRecentStepUp(currentUserId());

        Object payload = objectMapper.convertValue(assemble(request, route), route.type());

        Object result = payload instanceof Command<?> c ? mediator.send(c) : mediator.ask((Query<?>) payload);

        HttpStatus status = route.status();
        if (status == HttpStatus.NO_CONTENT || result == null) {
            return ResponseEntity.status(status == HttpStatus.OK ? HttpStatus.NO_CONTENT : status).build();
        }
        return ResponseEntity.status(status).body(result);
    }

    /** body  <  query string  <  path variables  <  authenticated principal. */
    @SuppressWarnings("unchecked")
    private ObjectNode assemble(HttpServletRequest request, FlexRouteTable.Route route) throws IOException {
        ObjectNode node = objectMapper.createObjectNode();

        if (request.getContentLengthLong() != 0 && request.getContentType() != null
                && request.getContentType().toLowerCase().contains("json")) {
            JsonNode body = objectMapper.readTree(request.getInputStream());
            if (body != null && body.isObject()) node.setAll((ObjectNode) body);
        }

        request.getParameterMap().forEach((name, values) -> {
            if (values.length == 1) node.put(name, values[0]);
            else {
                var arr = node.putArray(name);
                for (String v : values) arr.add(v);
            }
        });

        Map<String, String> pathVars =
                (Map<String, String>) request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        if (pathVars != null) pathVars.forEach(node::put);

        for (RecordComponent rc : route.type().getRecordComponents()) {
            CurrentUser marker = rc.getAnnotation(CurrentUser.class);
            if (marker == null) continue;
            UUID id = marker.required() ? currentUserId() : optionalCurrentUserId();
            if (id == null) node.putNull(rc.getName());
            else node.put(rc.getName(), id.toString());
        }
        return node;
    }

    private static UUID optionalCurrentUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.isAuthenticated() && auth.getPrincipal() instanceof User user ? user.getId() : null;
    }

    private static UUID currentUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getPrincipal() instanceof User user) {
            return user.getId();
        }
        throw new AuthenticationCredentialsNotFoundException("Authentication required");
    }
}
