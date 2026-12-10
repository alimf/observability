package org.alim.product.config;

import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.ArraySchema;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.DateTimeSchema;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.security.SecurityScheme;

/**
 * The OpenAPI document ({@code /v3/api-docs}, Swagger UI at {@code /swagger-ui.html}), generated from the
 * controllers and their annotations.
 * <p>
 * Every 4xx/5xx response is documented as an RFC 9457 problem with this system's extensions ({@code code},
 * {@code timestamp}, {@code errors}), so the controllers only describe what each status means.
 */
@Configuration
public class OpenApiConfiguration {

    /**
     * Name of the security scheme operations refer to in {@code @SecurityRequirement}.
     */
    public static final String BEARER = "bearer-jwt";

    private static final String PROBLEM = "Problem";

    @Bean
    OpenAPI productServiceOpenApi() {

        return new OpenAPI()
                .info(new Info()
                        .title("Product service API")
                        .version("v1")
                        .description("Catalogue & Pricing: products, their prices and lifecycle. Tokens are issued "
                                + "by user-service (POST /api/v1/auth/login); changes need the ADMIN role."))
                .components(new Components()
                        .addSecuritySchemes(BEARER, new SecurityScheme()
                                .type(SecurityScheme.Type.HTTP)
                                .scheme("bearer")
                                .bearerFormat("JWT")));
    }

    @Bean
    OpenApiCustomizer problemResponses() {

        Content problem = new Content().addMediaType(
                org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                new MediaType().schema(new Schema<>().$ref("#/components/schemas/" + PROBLEM)));

        // Registered here rather than on the OpenAPI bean: springdoc prunes schemas that nothing references yet.
        return openApi -> {
            openApi.getComponents().addSchemas(PROBLEM, problemSchema());
            openApi.getPaths().values().forEach(path -> path.readOperations().forEach(operation ->
                    operation.getResponses().forEach((status, response) -> {
                        if (!status.startsWith("2")) {
                            response.setContent(problem);
                        }
                    })));
        };
    }

    private static Schema<?> problemSchema() {

        Schema<?> violation = new ObjectSchema()
                .addProperty("field", new StringSchema().example("price"))
                .addProperty("message", new StringSchema().example("price must be greater than zero"));

        return new ObjectSchema()
                .description("RFC 9457 problem details")
                .addProperty("type", new StringSchema().example("about:blank"))
                .addProperty("title", new StringSchema().example("Conflict"))
                .addProperty("status", new IntegerSchema().example(409))
                .addProperty("detail", new StringSchema().example("Product … is ARCHIVED and can't be renamed"))
                .addProperty("instance", new StringSchema().example("/api/v1/products/…"))
                .addProperty("code", new StringSchema()
                        .description("Stable, machine-readable error code")
                        .example("PRODUCT_STATE_CONFLICT"))
                .addProperty("timestamp", new DateTimeSchema())
                .addProperty("errors", new ArraySchema()
                        .description("Field errors, for VALIDATION_ERROR (400) and INVALID_* (422)")
                        .items(violation));
    }
}
