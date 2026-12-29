package ak.dev.nibras.app.config.openapi;

import ak.dev.nibras.app.cqrs.Command;
import ak.dev.nibras.app.cqrs.Query;
import ak.dev.nibras.app.cqrs.flex.CurrentUser;
import ak.dev.nibras.app.cqrs.flex.FlexRouteTable;
import io.swagger.v3.core.converter.AnnotatedType;
import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.core.converter.ResolvedSchema;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.parameters.RequestBody;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Documents FlexAPI routes. They are served by one generic dispatcher method,
 * so springdoc sees them without parameters or types; this fills each in from
 * its command/query record: path and query parameters, the JSON body, the
 * success response type ({@code R} of {@code Command<R>} / {@code Query<R>})
 * and the shared error shape. Components marked {@link CurrentUser} come from
 * the token and are never part of the contract.
 */
@Component
@RequiredArgsConstructor
public class FlexOpenApiCustomizer implements OpenApiCustomizer {

    private static final Pattern PATH_VAR = Pattern.compile("\\{(\\w+)}");

    private final FlexRouteTable routes;

    @Override
    public void customise(OpenAPI openApi) {
        if (openApi.getPaths() == null) return;
        Components components = openApi.getComponents() != null ? openApi.getComponents() : new Components();
        openApi.setComponents(components);
        // The one error shape every endpoint returns (registered here: springdoc
        // rebuilds the component list after the OpenAPI bean is created).
        ResolvedSchema error = ModelConverters.getInstance()
                .resolveAsResolvedSchema(new AnnotatedType(ak.dev.nibras.app.common.dto.ApiErrorResponse.class));
        if (error != null && error.schema != null) {
            components.addSchemas("ApiError", error.schema);
            if (error.referencedSchemas != null) error.referencedSchemas.forEach((k, v) -> {
                if (!"ApiErrorResponse".equals(k)) components.addSchemas(k, v);
            });
        }
        for (FlexRouteTable.Route route : routes.all()) {
            PathItem item = openApi.getPaths().get(route.pattern());
            if (item == null) {
                item = new PathItem();
                openApi.getPaths().addPathItem(route.pattern(), item);
            }
            item.operation(PathItem.HttpMethod.valueOf(route.httpMethod()), describe(route, components));
        }
    }

    private Operation describe(FlexRouteTable.Route route, Components components) {
        Class<?> type = route.type();
        Set<String> pathVars = new LinkedHashSet<>();
        Matcher m = PATH_VAR.matcher(route.pattern());
        while (m.find()) pathVars.add(m.group(1));
        boolean readOnly = Query.class.isAssignableFrom(type) && "GET".equals(route.httpMethod());

        Operation op = new Operation()
                .operationId(Character.toLowerCase(type.getSimpleName().charAt(0)) + type.getSimpleName().substring(1))
                .summary(words(type.getSimpleName()))
                .addTagsItem(tagOf(route.pattern()));
        if (route.stepUp()) {
            op.description("Sensitive action: requires a recent password re-entry (POST /api/v1/security/step-up).");
        }

        ObjectSchema body = new ObjectSchema();
        for (RecordComponent rc : type.getRecordComponents()) {
            if (rc.isAnnotationPresent(CurrentUser.class)) continue;
            Schema<?> schema = schemaOf(rc.getGenericType(), components);
            boolean required = rc.isAnnotationPresent(NotNull.class) || rc.isAnnotationPresent(NotBlank.class);
            if (pathVars.contains(rc.getName())) {
                op.addParametersItem(new Parameter().in("path").name(rc.getName()).required(true).schema(schema));
            } else if (readOnly || "DELETE".equals(route.httpMethod())) {
                op.addParametersItem(new Parameter().in("query").name(rc.getName()).required(required).schema(schema));
            } else {
                body.addProperty(rc.getName(), schema);
                if (required) body.addRequiredItem(rc.getName());
            }
        }
        if (body.getProperties() != null && !body.getProperties().isEmpty()) {
            op.requestBody(new RequestBody().required(true)
                    .content(new Content().addMediaType("application/json", new MediaType().schema(body))));
        }

        ApiResponses responses = new ApiResponses();
        HttpStatus status = route.status();
        Type result = resultType(type);
        ApiResponse ok = new ApiResponse().description(status.getReasonPhrase());
        if (status != HttpStatus.NO_CONTENT && result != null && result != Void.class) {
            ok.content(new Content().addMediaType("application/json", new MediaType().schema(schemaOf(result, components))));
        }
        responses.addApiResponse(String.valueOf(status.value()), ok);
        Schema<?> error = new Schema<>().$ref("#/components/schemas/ApiError");
        for (String code : List.of("400", "401", "403", "404")) {
            responses.addApiResponse(code, new ApiResponse().description(HttpStatus.valueOf(Integer.parseInt(code))
                    .getReasonPhrase()).content(new Content().addMediaType("application/json", new MediaType().schema(error))));
        }
        return op.responses(responses);
    }

    /** {@code R} of the {@code Command<R>} or {@code Query<R>} the record implements. */
    private static Type resultType(Class<?> type) {
        for (Type t : type.getGenericInterfaces()) {
            if (t instanceof ParameterizedType p && (p.getRawType() == Command.class || p.getRawType() == Query.class)) {
                return p.getActualTypeArguments()[0];
            }
        }
        return null;
    }

    private static Schema<?> schemaOf(Type type, Components components) {
        ResolvedSchema resolved = ModelConverters.getInstance()
                .resolveAsResolvedSchema(new AnnotatedType(type).resolveAsRef(true));
        if (resolved == null || resolved.schema == null) return new ObjectSchema();
        if (resolved.referencedSchemas != null) {
            resolved.referencedSchemas.forEach((name, s) -> {
                if (components.getSchemas() == null || !components.getSchemas().containsKey(name)) {
                    components.addSchemas(name, s);
                }
            });
        }
        return resolved.schema;
    }

    /** {@code /api/v1/admin/knowledge/topics/...} → "admin knowledge"; {@code /api/v1/topics/...} → "topics". */
    private static String tagOf(String pattern) {
        String[] parts = pattern.replaceFirst("^/api/v1/", "").split("/");
        if (parts.length > 1 && parts[0].equals("admin")) return "admin " + parts[1];
        return parts[0];
    }

    private static String words(String camel) {
        String s = camel.replaceAll("(Command|Query)$", "").replaceAll("([a-z])([A-Z])", "$1 $2").toLowerCase(Locale.ROOT);
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
