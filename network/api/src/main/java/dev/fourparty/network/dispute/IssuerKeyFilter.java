package dev.fourparty.network.dispute;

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
 * Identifies the calling issuer by its key (ADR 0036, extending ADR 0022): the SHA-256 must belong to an ACTIVE
 * issuer. The member is handed to the controller as a request attribute.
 */
public class IssuerKeyFilter extends OncePerRequestFilter {

    private static final String ATTRIBUTE = IssuerKeyFilter.class.getName() + ".issuer";

    private final RegistryService registry;
    private final ProblemWriter problems;

    public IssuerKeyFilter(RegistryService registry, ProblemWriter problems) {
        this.registry = registry;
        this.problems = problems;
    }

    public static Member issuer(HttpServletRequest request) {
        return (Member) request.getAttribute(ATTRIBUTE);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        Optional<Member> issuer = header != null && header.startsWith("Bearer ")
                ? registry.findActiveIssuer(header.substring("Bearer ".length()))
                : Optional.empty();
        if (issuer.isEmpty()) {
            response.setHeader("WWW-Authenticate", "Bearer");
            problems.write(request, response, ErrorCode.UNAUTHORIZED, "A valid issuer key is required.");
            return;
        }
        request.setAttribute(ATTRIBUTE, issuer.get());
        chain.doFilter(request, response);
    }
}
