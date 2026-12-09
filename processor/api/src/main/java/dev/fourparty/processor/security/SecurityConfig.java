package dev.fourparty.processor.security;

import dev.fourparty.processor.error.ProblemWriter;
import dev.fourparty.processor.merchant.MerchantKeyFilter;
import dev.fourparty.processor.merchant.MerchantService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.SecurityContextHolderFilter;

/**
 * Who may call what (ADR 0024). The admin API ({@code /admin/**}) takes the operator key; the terminal
 * page's API ({@code /terminal/**}) takes a session token, checked by the service (ADR 0026); everything
 * else but health is the merchant API and takes a merchant's API key. Separate chains, so one kind of
 * key never opens the other's door.
 */
@Configuration
public class SecurityConfig {

    @Bean
    @Order(0)
    SecurityFilterChain adminFilterChain(HttpSecurity http, OperatorProperties operator, ProblemWriter problems)
            throws Exception {
        http.securityMatcher("/admin/**")
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .addFilterAfter(new BearerKeyFilter(operator.key(), problems), SecurityContextHolderFilter.class);
        return http.build();
    }

    /** The hosted terminal page's API: each request carries its session's token, checked per session. */
    @Bean
    @Order(1)
    SecurityFilterChain terminalFilterChain(HttpSecurity http) throws Exception {
        http.securityMatcher("/terminal/**")
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
        return http.build();
    }

    @Bean
    SecurityFilterChain merchantFilterChain(HttpSecurity http, MerchantService merchants, ProblemWriter problems)
            throws Exception {
        http.csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .addFilterAfter(new MerchantsOnly(merchants, problems), SecurityContextHolderFilter.class);
        return http.build();
    }

    /** A merchant key on everything except the health probes and the Prometheus scrape (PL5). */
    static final class MerchantsOnly extends MerchantKeyFilter {
        MerchantsOnly(MerchantService merchants, ProblemWriter problems) {
            super(merchants, problems);
        }

        @Override
        protected boolean shouldNotFilter(HttpServletRequest request) {
            return request.getRequestURI().startsWith("/actuator/health")
                    || request.getRequestURI().equals("/actuator/prometheus");
        }
    }
}
