package dev.fourparty.neobank.authorization;

import dev.fourparty.neobank.error.ProblemWriter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.SecurityContextHolderFilter;

/**
 * The card network's own filter chain for {@code /network/**} (ADR 0021): its key, not a user's JWT.
 * Ordered first, so the user chain never sees these paths.
 */
@Configuration
public class NetworkSecurityConfig {

    @Bean
    @Order(0)
    SecurityFilterChain networkFilterChain(HttpSecurity http, NetworkProperties properties, ProblemWriter problems)
            throws Exception {
        http.securityMatcher("/network/**")
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .addFilterAfter(new NetworkKeyFilter(properties, problems), SecurityContextHolderFilter.class);
        return http.build();
    }
}
