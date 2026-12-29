package ak.dev.nibras.app.cqrs.flex;

import ak.dev.nibras.app.cqrs.Command;
import ak.dev.nibras.app.cqrs.Query;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Finds every {@link FlexEndpoint} command/query on the classpath at startup
 * and registers its route with Spring MVC — the "automatic REST routing".
 * A mis-declared endpoint (not a Command/Query, not a record, duplicate route)
 * fails the boot instead of surfacing as a runtime 404.
 */
@Slf4j
@Component
public class FlexApiRegistrar implements SmartInitializingSingleton {

    private static final String BASE_PACKAGE = "ak.dev.nibras";

    private final RequestMappingHandlerMapping handlerMapping;
    private final FlexApiDispatcher dispatcher;
    private final FlexRouteTable routes;

    /** Qualified: actuator adds a second RequestMappingHandlerMapping (controllerEndpointHandlerMapping). */
    public FlexApiRegistrar(@Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping handlerMapping,
                            FlexApiDispatcher dispatcher, FlexRouteTable routes) {
        this.handlerMapping = handlerMapping;
        this.dispatcher = dispatcher;
        this.routes = routes;
    }

    @Override
    public void afterSingletonsInstantiated() {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(FlexEndpoint.class));

        for (BeanDefinition def : scanner.findCandidateComponents(BASE_PACKAGE)) {
            Class<?> type = load(def.getBeanClassName());
            FlexEndpoint ep = type.getAnnotation(FlexEndpoint.class);

            if (!type.isRecord() || !(Command.class.isAssignableFrom(type) || Query.class.isAssignableFrom(type))) {
                throw new IllegalStateException("@FlexEndpoint must be on a record implementing Command or Query: "
                        + type.getName());
            }
            RequestMethod verb = ep.method();
            if (Query.class.isAssignableFrom(type) && verb != RequestMethod.GET) {
                throw new IllegalStateException("A Query must be exposed with GET: " + type.getName());
            }

            routes.add(new FlexRouteTable.Route(verb.name(), ep.path(), type, ep.status(), ep.stepUp()));
            RequestMappingInfo info = RequestMappingInfo.paths(ep.path()).methods(verb).build();
            handlerMapping.registerMapping(info, dispatcher, FlexApiDispatcher.DISPATCH_METHOD);
            log.info("[FLEX] {} {} -> {}", verb, ep.path(), type.getSimpleName());
        }
    }

    private static Class<?> load(String name) {
        try {
            return Class.forName(name);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }
}
