package com.abhi.dsaledger.web;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;

import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The API description: access tokens as a bearer scheme (Swagger UI's "Authorize" button), and the error body
 * every endpoint can return, RFC 9457 problem details with this API's extra fields.
 */
@Configuration
public class OpenApiConfig {

    static final String BEARER = "bearer";

    @Bean
    OpenAPI dsaLedgerOpenApi() {
        @SuppressWarnings("rawtypes")
        Schema problem = new ObjectSchema()
            .addProperty("type", new StringSchema())
            .addProperty("title", new StringSchema())
            .addProperty("status", new IntegerSchema())
            .addProperty("detail", new StringSchema())
            .addProperty("instance", new StringSchema())
            .addProperty("requestId", new StringSchema().description("quote it when reporting a problem"))
            .addProperty("errors", new io.swagger.v3.oas.models.media.ArraySchema().items(new ObjectSchema()
                .addProperty("field", new StringSchema()).addProperty("message", new StringSchema())));
        return new OpenAPI()
            .info(new Info().title("DSA Ledger API").version("v1"))
            .components(new Components()
                .addSecuritySchemes(BEARER, new SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer")
                    .bearerFormat("JWT").description("An access token from POST /api/auth/login"))
                .addSchemas("Problem", problem))
            .addSecurityItem(new SecurityRequirement().addList(BEARER));
    }

    /** Adds the problem+json error answer to every operation that does not describe its own. */
    @Bean
    OpenApiCustomizer problemResponses() {
        return api -> api.getPaths().values().forEach(path -> path.readOperations().forEach(op -> {
            if (op.getResponses() != null && !op.getResponses().containsKey("default")) {
                op.getResponses().addApiResponse("default", new ApiResponse().description("An error")
                    .content(new Content().addMediaType("application/problem+json",
                        new MediaType().schema(new Schema<>().$ref("#/components/schemas/Problem")))));
            }
        }));
    }
}
