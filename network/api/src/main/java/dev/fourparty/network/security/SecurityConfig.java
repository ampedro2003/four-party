package dev.fourparty.network.security;

import dev.fourparty.network.dispute.IssuerKeyFilter;
import dev.fourparty.network.error.ProblemWriter;
import dev.fourparty.network.registry.RegistryService;
import dev.fourparty.network.routing.AcquirerKeyFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.SecurityContextHolderFilter;

/**
 * Who may call what. Acquirers' interface ({@code /acquirer/**}) takes an acquirer's key (C2);
 * issuers' ({@code /issuer/**}, disputes) an issuer's key (ADR 0036); everything else but health is the operator API and takes the operator key (C1). Separate chains,
 * so one kind of key never opens the other's door.
 */
@Configuration
public class SecurityConfig {

    @Bean
    @Order(0)
    SecurityFilterChain acquirerFilterChain(HttpSecurity http, RegistryService registry, ProblemWriter problems)
            throws Exception {
        http.securityMatcher("/acquirer/**")
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .addFilterAfter(new AcquirerKeyFilter(registry, problems), SecurityContextHolderFilter.class);
        return http.build();
    }

    @Bean
    @Order(1)
    SecurityFilterChain issuerFilterChain(HttpSecurity http, RegistryService registry, ProblemWriter problems)
            throws Exception {
        http.securityMatcher("/issuer/**")
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .addFilterAfter(new IssuerKeyFilter(registry, problems), SecurityContextHolderFilter.class);
        return http.build();
    }

    @Bean
    SecurityFilterChain operatorFilterChain(HttpSecurity http, OperatorProperties operator, ProblemWriter problems)
            throws Exception {
        http.csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .addFilterAfter(new OperatorOnly(operator.key(), problems), SecurityContextHolderFilter.class);
        return http.build();
    }

    /** The operator key on everything except the health probes and the Prometheus scrape (PL5). */
    static final class OperatorOnly extends BearerKeyFilter {
        OperatorOnly(String key, ProblemWriter problems) {
            super(key, problems);
        }

        @Override
        protected boolean shouldNotFilter(jakarta.servlet.http.HttpServletRequest request) {
            return request.getRequestURI().startsWith("/actuator/health")
                    || request.getRequestURI().equals("/actuator/prometheus");
        }
    }
}
