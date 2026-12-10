package com.nexusdb.server;

import tools.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import java.time.Duration;
import java.util.List;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Base64;
import java.util.Set;
import java.util.UUID;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.context.annotation.Bean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;

@Configuration
class SecurityConfiguration {
    static final String ISSUER = "nexusdb";
    static final String AUDIENCE = "nexusdb-api";

    @Bean
    SecretKeySpec jwtKey(ServerSettings settings) {
        byte[] bytes = Base64.getDecoder().decode(settings.jwtKeyBase64());
        if (bytes.length < 32) {
            throw new IllegalArgumentException("NEXUS_JWT_KEY_BASE64 must encode at least 32 random bytes");
        }
        if (settings.tokenTtl().compareTo(Duration.ofSeconds(1)) < 0
                || settings.tokenTtl().compareTo(Duration.ofHours(24)) > 0) {
            throw new IllegalArgumentException("Token lifetime must be between 1 second and 24 hours");
        }
        return new SecretKeySpec(bytes, "HmacSHA256");
    }

    @Bean
    JwtEncoder jwtEncoder(SecretKeySpec jwtKey) {
        return new NimbusJwtEncoder(new ImmutableSecret<>(jwtKey));
    }

    @Bean
    JwtDecoder jwtDecoder(SecretKeySpec jwtKey, MeterRegistry meters, JdbcClient jdbc) {
        var decoder = NimbusJwtDecoder.withSecretKey(jwtKey).macAlgorithm(MacAlgorithm.HS256).build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(new JwtTimestampValidator(Duration.ZERO),
                new JwtIssuerValidator(ISSUER), jwt -> {
                    try {
                        if (jwt.getExpiresAt() != null && jwt.getIssuedAt() != null
                                && jwt.getExpiresAt().isAfter(jwt.getIssuedAt())
                                && !jwt.getIssuedAt().isAfter(java.time.Instant.now().plusSeconds(5))
                                && jwt.getAudience() != null && jwt.getAudience().equals(List.of(AUDIENCE))
                                && jwt.getSubject() != null
                                && UUID.fromString(jwt.getSubject()).toString().equals(jwt.getSubject())
                                && Set.of("USER", "ADMIN").contains(java.util.Objects.toString(jwt.getClaimAsString("role"), ""))) {
                            if (!"ADMIN".equals(jwt.getClaimAsString("role"))
                                    || jdbc.sql("SELECT EXISTS (SELECT 1 FROM accounts WHERE id=:id AND role='ADMIN')")
                                    .param("id", UUID.fromString(jwt.getSubject())).query(Boolean.class).single()) {
                                return OAuth2TokenValidatorResult.success();
                            }
                        }
                    } catch (IllegalArgumentException | org.springframework.dao.DataAccessException ignored) {
                        // A noncanonical subject cannot be used as an account ID.
                    }
                    return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token"));
                }));
        var timing = meters.timer("nexus.jwt.validation");
        return token -> timing.record(() -> decoder.decode(token));
    }

    @Bean
    BCryptPasswordEncoder passwords() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    SecurityFilterChain security(HttpSecurity http, ObjectMapper json, RequestLimits limits,
                                 @Value("${management.server.port:-1}") int managementPort,
                                 @Value("${server.port:8080}") int serverPort) throws Exception {
        var denied = new org.springframework.security.oauth2.server.resource.web.BearerTokenAuthenticationEntryPoint();
        org.springframework.security.web.AuthenticationEntryPoint unauthorized = (request, response, failure) -> {
            denied.commence(request, response, failure);
            // Avoid reflecting token-validation details in headers or bodies.
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
            response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            json.writeValue(response.getOutputStream(), ApiProblems.problem(HttpStatus.UNAUTHORIZED,
                    "A valid bearer token is required", request));
        };
        var jwtRoles = new JwtAuthenticationConverter();
        jwtRoles.setJwtGrantedAuthoritiesConverter(jwt ->
                List.of(new SimpleGrantedAuthority("ROLE_" + jwt.getClaimAsString("role"))));
        return http.csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(sessions -> sessions.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/register", "/api/v1/auth/login").permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/health/**", "/readyz", "/livez", "/swagger-ui.html", "/swagger-ui/**",
                                "/v3/api-docs", "/v3/api-docs/**", "/v3/api-docs.yaml").permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/prometheus")
                        .access((auth, context) -> new AuthorizationDecision(
                                managementPort > 0 && managementPort != serverPort && managementPort == context.getRequest().getLocalPort()))
                        .requestMatchers("/actuator/metrics", "/actuator/metrics/**", "/actuator/reconciliation", "/internal/admin/storage/**")
                        .hasRole("ADMIN")
                        .anyRequest().authenticated())
                .exceptionHandling(errors -> errors.authenticationEntryPoint(unauthorized))
                .oauth2ResourceServer(oauth ->
                        oauth.jwt(jwt -> jwt.jwtAuthenticationConverter(jwtRoles)).authenticationEntryPoint(unauthorized))
                .addFilterAfter(new RateLimitFilter(limits, json), BearerTokenAuthenticationFilter.class)
                .build();
    }
}
