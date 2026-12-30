package com.evolthia.citaflow;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
class SecurityConfiguration {
    @Bean
    SecurityFilterChain apiSecurity(HttpSecurity http, DemoAccess demo,
                                    @Value("${springdoc.swagger-ui.enabled:false}")
                                    boolean swaggerEnabled) throws Exception {
        return http.addFilterAfter(demo.guard(), org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter.class)
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(access -> {
                    if (swaggerEnabled) {
                        access.requestMatchers(HttpMethod.GET, "/swagger-ui.html", "/swagger-ui/**",
                                "/v3/api-docs", "/v3/api-docs/**", "/v3/api-docs.yaml").permitAll();
                    }
                    access.requestMatchers(HttpMethod.GET, "/api/v1/showcase/snapshot").permitAll()
                            .requestMatchers(HttpMethod.POST, "/api/v1/showcase/start", "/api/v1/showcase/logout").permitAll()
                            .requestMatchers("/api/v1/showcase/**").denyAll();
                    access.requestMatchers(HttpMethod.GET, WhatsAppWebhookController.PATH,
                                    WhatsAppBookings.REMINDER_IMAGE_PATH).permitAll()
                            .requestMatchers(HttpMethod.HEAD, WhatsAppBookings.REMINDER_IMAGE_PATH).permitAll()
                            .requestMatchers(HttpMethod.POST, WhatsAppWebhookController.PATH,
                                    MarketingContactController.PATH).permitAll();
                    access.requestMatchers(HttpMethod.GET, "/api/v1/public/*/marketing-unsubscribe").permitAll()
                            .requestMatchers(HttpMethod.POST, "/api/v1/public/*/marketing-unsubscribe").permitAll()
                            .requestMatchers(HttpMethod.GET, "/api/v1/public/*/closures", "/api/v1/public/*/theme", "/api/v1/public/*/services",
                                    "/api/v1/public/*/availability", "/api/v1/public/*/professionals",
                                    "/api/v1/public/*/slots", "/api/v1/public/*/reviews").permitAll()
                            .requestMatchers(HttpMethod.POST, "/api/v1/auth/login", "/api/v1/auth/session",
                                    "/api/v1/auth/password-recovery", "/api/v1/auth/password-recovery/confirm",
                                    "/api/v1/auth/demo/start", "/api/v1/auth/demo/reserve",
                                    "/api/v1/auth/demo/exchange", "/api/v1/auth/demo/resume", "/api/v1/auth/demo/logout",
                                    "/api/v1/auth/logout", "/api/v1/public/*/appointments",
                                    "/api/v1/public/*/reviews", "/api/v1/public/*/reviews/invitation",
                                    "/api/v1/public/*/appointments/manage",
                                    "/api/v1/public/*/appointments/*/manage", "/api/v1/public/*/appointments/*/slots").permitAll()
                            .anyRequest().authenticated();
                })
                .oauth2ResourceServer(server -> server.jwt(Customizer.withDefaults()))
                .build();
    }
}
