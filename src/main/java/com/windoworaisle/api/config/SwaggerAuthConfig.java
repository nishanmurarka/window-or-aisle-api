package com.windoworaisle.api.config;

import io.swagger.v3.oas.annotations.Hidden;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springdoc.core.properties.SwaggerUiConfigProperties;
import org.springdoc.core.properties.SwaggerUiOAuthProperties;
import org.springdoc.core.providers.ObjectMapperProvider;
import org.springdoc.webmvc.ui.SwaggerIndexPageTransformer;
import org.springdoc.webmvc.ui.SwaggerIndexTransformer;
import org.springdoc.webmvc.ui.SwaggerWelcomeCommon;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.resource.ResourceTransformerChain;
import org.springframework.web.servlet.resource.TransformedResource;

@Configuration
@ConditionalOnProperty(name = "springdoc.swagger-ui.enabled", havingValue = "true")
public class SwaggerAuthConfig {
    private static final String SCRIPT_TAG = "<script src=\"./auto-auth.js\" charset=\"UTF-8\"></script>";

    @Bean
    SwaggerIndexTransformer swaggerIndexTransformer(
            SwaggerUiConfigProperties swaggerUiConfig,
            SwaggerUiOAuthProperties swaggerUiOAuthProperties,
            SwaggerWelcomeCommon swaggerWelcomeCommon,
            ObjectMapperProvider objectMapperProvider) {
        return new SwaggerIndexPageTransformer(
                swaggerUiConfig, swaggerUiOAuthProperties, swaggerWelcomeCommon, objectMapperProvider) {
            @Override
            public Resource transform(
                    HttpServletRequest request, Resource resource, ResourceTransformerChain transformerChain)
                    throws IOException {
                Resource transformed = super.transform(request, resource, transformerChain);
                if (!"index.html".equals(resource.getFilename())) {
                    return transformed;
                }
                String html = new String(transformed.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                if (html.contains("./auto-auth.js") || !html.contains("</body>")) {
                    return transformed;
                }
                String updated = html.replace("</body>", "  " + SCRIPT_TAG + "\n  </body>");
                return new TransformedResource(resource, updated.getBytes(StandardCharsets.UTF_8));
            }
        };
    }

    @Hidden
    @RestController
    static class SwaggerAutoAuthScriptController {
        private final Resource script = new ClassPathResource("swagger/auto-auth.js");

        @GetMapping(value = "/swagger-ui/auto-auth.js", produces = "application/javascript")
        ResponseEntity<Resource> script() {
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noCache())
                    .contentType(MediaType.parseMediaType("application/javascript;charset=UTF-8"))
                    .body(script);
        }
    }
}
