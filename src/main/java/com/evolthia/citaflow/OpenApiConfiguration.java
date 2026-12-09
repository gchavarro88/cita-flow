package com.evolthia.citaflow;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.OAuthFlow;
import io.swagger.v3.oas.models.security.OAuthFlows;
import io.swagger.v3.oas.models.security.Scopes;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import java.util.List;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class OpenApiConfiguration {
    private static final String ACCESS_TOKEN = "bearerAuth";

    @Bean
    OpenAPI citaFlowApi(@Value("${citaflow.swagger-oauth-issuer:}") String issuer) {
        var api = new OpenAPI().info(new Info()
                        .title("CitaFlow API")
                        .version("v1")
                        .description("Empresas, catálogo, empleados, disponibilidad y reservas"))
                .components(new Components().addSecuritySchemes(ACCESS_TOKEN, new SecurityScheme()
                        .type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT")
                        .description("Access token del proveedor OIDC configurado para CitaFlow")))
                .addSecurityItem(new SecurityRequirement().addList(ACCESS_TOKEN));
        if (!issuer.isBlank()) {
            String oidc = issuer.replaceFirst("/$", "") + "/protocol/openid-connect";
            api.getComponents().addSecuritySchemes("keycloak", new SecurityScheme()
                    .type(SecurityScheme.Type.OAUTH2)
                    .flows(new OAuthFlows().authorizationCode(new OAuthFlow()
                            .authorizationUrl(oidc + "/auth")
                            .tokenUrl(oidc + "/token")
                            .scopes(new Scopes().addString("openid", "OpenID Connect")))));
            api.addSecurityItem(new SecurityRequirement().addList("keycloak", List.of("openid")));
        }
        return api;
    }

    @Bean
    OpenApiCustomizer publicBookingSecurity() {
        return api -> api.getPaths().forEach((path, item) -> {
            if (path.startsWith("/api/v1/public/") || path.equals("/api/v1/auth/login")) {
                item.readOperations().forEach(operation -> operation.setSecurity(List.of()));
            }
        });
    }
}
