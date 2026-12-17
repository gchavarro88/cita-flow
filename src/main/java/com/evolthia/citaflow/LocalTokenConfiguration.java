package com.evolthia.citaflow;

import java.util.Base64;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;

@Configuration(proxyBeanMethods = false)
class LocalTokenConfiguration {
    static final String ISSUER = "https://auth.citaflow.internal";

    @Bean
    PasswordEncoder passwordEncoder() {
        return Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8();
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "citaflow.auth.mode", havingValue = "local", matchIfMissing = true)
    static class Tokens {
        @Bean
        SecretKeySpec citaflowSigningKey(@Value("${CITAFLOW_AUTH_SIGNING_KEY:}") String encoded) {
            byte[] bytes = Base64.getDecoder().decode(encoded);
            if (bytes.length < 32) {
                throw new IllegalStateException("CITAFLOW_AUTH_SIGNING_KEY must contain at least 32 Base64-encoded bytes");
            }
            return new SecretKeySpec(bytes, "HmacSHA256");
        }

        @Bean
        JwtEncoder jwtEncoder(SecretKeySpec key) {
            return new NimbusJwtEncoder(new com.nimbusds.jose.jwk.source.ImmutableSecret<>(key));
        }

        @Bean
        JwtDecoder jwtDecoder(SecretKeySpec key, BrowserSessions sessions) {
            var decoder = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
            var issuer = JwtValidators.createDefaultWithIssuer(ISSUER);
            decoder.setJwtValidator(token -> {
                var validation = issuer.validate(token);
                String sessionId = token.getClaimAsString("sid");
                if (validation.hasErrors() || sessionId == null || sessions.isActive(sessionId)) return validation;
                return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "Session ended", null));
            });
            return decoder;
        }
    }
}
