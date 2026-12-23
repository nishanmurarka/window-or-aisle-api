package com.windoworaisle.api.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@io.swagger.v3.oas.annotations.security.SecurityScheme(name="applicationJwt", type=io.swagger.v3.oas.annotations.enums.SecuritySchemeType.HTTP, scheme="bearer", bearerFormat="JWT")
public class OpenApiConfig {
    @Bean
    public OpenAPI api() {
        return new OpenAPI().info(new Info().title("WindowOrAisle API").version("v1")
                .description("Backend API for Google OIDC login (browser redirect to /oauth2/authorization/google), "
                        + "CSRF-protected refresh/logout cookies, bearer JWT authentication, passenger profile completion, "
                        + "cached public airport directory, flight lookup, and potential same-flight traveller search."));
    }
}
