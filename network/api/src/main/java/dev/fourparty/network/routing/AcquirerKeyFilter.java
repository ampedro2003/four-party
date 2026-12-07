package dev.fourparty.network.routing;

import dev.fourparty.network.error.ErrorCode;
import dev.fourparty.network.error.ProblemWriter;
import dev.fourparty.network.registry.Member;
import dev.fourparty.network.registry.RegistryService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Identifies the calling acquirer by its key (ADR 0022): the key's SHA-256 must belong to an ACTIVE
 * acquirer. The member is handed to the controller as a request attribute.
 */
public class AcquirerKeyFilter extends OncePerRequestFilter {

    private static final String ATTRIBUTE = AcquirerKeyFilter.class.getName() + ".acquirer";

    private final RegistryService registry;
    private final ProblemWriter problems;

    public AcquirerKeyFilter(RegistryService registry, ProblemWriter problems) {
        this.registry = registry;
        this.problems = problems;
    }

    public static Member acquirer(HttpServletRequest request) {
        return (Member) request.getAttribute(ATTRIBUTE);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        Optional<Member> acquirer = header != null && header.startsWith("Bearer ")
                ? registry.findActiveAcquirer(header.substring("Bearer ".length()))
                : Optional.empty();
        if (acquirer.isEmpty()) {
            response.setHeader("WWW-Authenticate", "Bearer");
            problems.write(request, response, ErrorCode.UNAUTHORIZED, "A valid acquirer key is required.");
            return;
        }
        request.setAttribute(ATTRIBUTE, acquirer.get());
        chain.doFilter(request, response);
    }
}
