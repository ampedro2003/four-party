package dev.fourparty.neobank.config;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import com.nimbusds.jose.proc.SecurityContext;
import dev.fourparty.neobank.auth.AuthProperties;
import dev.fourparty.neobank.auth.TokenService;
import dev.fourparty.neobank.auth.UserStatusFilter;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.error.ProblemWriter;
import dev.fourparty.neobank.user.UserService;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;

/**
 * Who may call what (ADR 0007).
 *
 * <ul>
 *   <li>Public: {@code POST /v1/users} (sign up), {@code POST /v1/sessions} (log in), health.
 *   <li>Everything else needs {@code Authorization: Bearer <JWT>}; Spring Security checks the HMAC
 *       signature, the issuer and the expiry, then {@link UserStatusFilter} refuses BLOCKED and CLOSED
 *       users.
 *   <li>Stateless: no HTTP session, no cookies. CSRF protection is off because CSRF abuses cookies the
 *       browser sends automatically; a bearer token is only sent when the app's code adds it.
 *   <li>Auth failures are Problem Details like every other error.
 * </ul>
 */
@Configuration
public class SecurityConfig {

    @Bean
    SecurityFilterChain securityFilterChain(
            HttpSecurity http, JwtDecoder jwtDecoder, UserService users, ProblemWriter problems) throws Exception {
        AuthenticationEntryPoint unauthorized = (request, response, e) -> {
            response.setHeader("WWW-Authenticate", "Bearer");
            problems.write(request, response, ErrorCode.UNAUTHORIZED, "A valid bearer token is required.");
        };
        AccessDeniedHandler forbidden =
                (request, response, e) -> problems.write(request, response, ErrorCode.FORBIDDEN, "Not allowed.");

        // Public routes ignore the Authorization header entirely. Otherwise a client that still sends an
        // old or garbled token when signing up or logging in would get a 401 from a public endpoint.
        DefaultBearerTokenResolver bearerTokens = new DefaultBearerTokenResolver();
        BearerTokenResolver tokenResolver = request ->
                isPublicOperation(request.getMethod(), request.getRequestURI()) ? null : bearerTokens.resolve(request);

        http.csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.requestMatchers(HttpMethod.POST, "/v1/users", "/v1/sessions")
                        .permitAll()
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/prometheus")
                        .permitAll()
                        .anyRequest()
                        .authenticated())
                .oauth2ResourceServer(oauth -> oauth.bearerTokenResolver(tokenResolver)
                        .jwt(jwt -> jwt.decoder(jwtDecoder))
                        .authenticationEntryPoint(unauthorized)
                        .accessDeniedHandler(forbidden))
                .exceptionHandling(handling ->
                        handling.authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden))
                .addFilterAfter(new UserStatusFilter(users, problems), BearerTokenAuthenticationFilter.class);
        return http.build();
    }

    /** The operations anyone may call. Must match the permitAll() rules above. */
    static boolean isPublicOperation(String method, String path) {
        return "POST".equals(method) && ("/v1/users".equals(path) || "/v1/sessions".equals(path));
    }

    @Bean
    JwtDecoder jwtDecoder(AuthProperties properties) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(secretKey(properties))
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        // Signature is always checked; also require our issuer and a valid exp/nbf (60 s clock skew).
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                new JwtTimestampValidator(), new JwtIssuerValidator(TokenService.ISSUER)));
        return decoder;
    }

    @Bean
    JwtEncoder jwtEncoder(AuthProperties properties) {
        return new NimbusJwtEncoder(new ImmutableSecret<SecurityContext>(secretKey(properties)));
    }

    /** bcrypt, cost 10 (Spring's default): about 100 ms per hash, slow enough to resist brute force. */
    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    private static SecretKey secretKey(AuthProperties properties) {
        return new SecretKeySpec(properties.jwtSecretBytes(), "HmacSHA256");
    }
}
