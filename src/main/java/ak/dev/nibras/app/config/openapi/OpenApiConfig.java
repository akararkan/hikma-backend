package ak.dev.nibras.app.config.openapi;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The OpenAPI 3 description of the v1 API: {@code /v3/api-docs} (JSON) and
 * {@code /swagger-ui.html}. Controllers are described by springdoc from their
 * methods; FlexAPI routes are described from their command/query records by
 * {@link FlexOpenApiCustomizer}.
 */
@Configuration
public class OpenApiConfig {

    static final String BEARER = "bearerAuth";

    @Bean
    public OpenAPI nibrasOpenApi() {
        Components components = new Components()
                .addSecuritySchemes(BEARER, new SecurityScheme()
                        .type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT")
                        .description("Access token from POST /api/v1/auth/login or /api/v1/auth/refresh."));
        return new OpenAPI()
                .info(new Info()
                        .title("Nibras API")
                        .version("v1")
                        .description("""
                                Islamic scholarship platform: posts, research, questions and answers, topics, \
                                messaging and safety.

                                **Conventions.** JSON in and out; send `Authorization: Bearer <token>`. Lists that \
                                take `cursor` are paged with an opaque token: pass back `nextCursor` until it is null. \
                                Errors have one shape (`ApiError`) with a machine-readable `code` and a `requestId` \
                                that is also returned in the `X-Request-Id` header. Mutating requests may carry an \
                                `Idempotency-Key` header; a retry with the same key replays the first answer. Papers \
                                and questions return an `ETag` (their version); send it back as `If-Match` when \
                                editing to get 412 instead of overwriting someone else's change."""))
                .components(components)
                .addSecurityItem(new SecurityRequirement().addList(BEARER));
    }
}
