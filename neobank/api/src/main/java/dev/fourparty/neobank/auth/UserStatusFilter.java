package dev.fourparty.neobank.auth;

import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.error.ProblemWriter;
import dev.fourparty.neobank.user.UserService;
import dev.fourparty.neobank.user.UserStatus;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Runs after Spring Security has verified the token's signature and expiry. Closes the gap a JWT leaves
 * (it can't be revoked) cheaply: one indexed lookup per request refuses users who are BLOCKED or CLOSED,
 * so blocking takes effect immediately, not when the token expires (ADR 0007). Also refuses tokens
 * naming a user that doesn't exist.
 *
 * <p>Not a Spring bean on purpose: as a {@code @Component}, Spring Boot would also register it as a
 * plain servlet filter, running it a second time outside the security chain. SecurityConfig creates it.
 */
public class UserStatusFilter extends OncePerRequestFilter {

    private final UserService users;
    private final ProblemWriter problems;

    public UserStatusFilter(UserService users, ProblemWriter problems) {
        this.users = users;
        this.problems = problems;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (!(authentication instanceof JwtAuthenticationToken jwtAuthentication)) {
            chain.doFilter(request, response); // public endpoint, or no token: Security decides
            return;
        }

        Optional<UUID> userId = CurrentUser.idIn(jwtAuthentication.getToken());
        Optional<UserStatus> status = userId.flatMap(users::statusOf);
        if (status.isEmpty()) {
            problems.write(request, response, ErrorCode.UNAUTHORIZED, "The token does not name a known user.");
            return;
        }
        switch (status.get()) {
            case BLOCKED -> problems.write(request, response, ErrorCode.USER_BLOCKED, "This user is blocked.");
            case CLOSED -> problems.write(request, response, ErrorCode.USER_CLOSED, "This user is closed.");
            case PENDING_VERIFICATION, ACTIVE, REJECTED -> chain.doFilter(request, response);
        }
    }
}
