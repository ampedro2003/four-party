package dev.fourparty.network.security;

import dev.fourparty.network.error.ProblemWriter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.SecurityContextHolderFilter;

/**
 * Who may call what. C1 has the operator API only: everything but health needs the operator key.
 * Members' own interfaces (C2) get their own chains, ordered before this one.
 */
@Configuration
public class SecurityConfig {

    @Bean
    SecurityFilterChain operatorFilterChain(HttpSecurity http, OperatorProperties operator, ProblemWriter problems)
            throws Exception {
        http.csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .addFilterAfter(new OperatorOnly(operator.key(), problems), SecurityContextHolderFilter.class);
        return http.build();
    }

    /** The operator key on everything except the health probes. */
    static final class OperatorOnly extends BearerKeyFilter {
        OperatorOnly(String key, ProblemWriter problems) {
            super(key, problems);
        }

        @Override
        protected boolean shouldNotFilter(jakarta.servlet.http.HttpServletRequest request) {
            return request.getRequestURI().startsWith("/actuator/health");
        }
    }
}
