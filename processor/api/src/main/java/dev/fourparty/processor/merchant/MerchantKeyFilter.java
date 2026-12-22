package dev.fourparty.processor.merchant;

import dev.fourparty.processor.error.ApiExceptionHandler;
import dev.fourparty.processor.error.ErrorCode;
import dev.fourparty.processor.error.ProblemWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Identifies the calling merchant by its API key (ADR 0024): the key's SHA-256 must belong to an active
 * key of an ACTIVE merchant. The merchant is handed to controllers as a request attribute.
 */
public class MerchantKeyFilter extends OncePerRequestFilter {

    private static final String ATTRIBUTE = MerchantKeyFilter.class.getName() + ".merchant";

    private final MerchantService merchants;
    private final ProblemWriter problems;

    public MerchantKeyFilter(MerchantService merchants, ProblemWriter problems) {
        this.merchants = merchants;
        this.problems = problems;
    }

    /** The authenticated merchant of this request. */
    public static Merchant merchant(HttpServletRequest request) {
        return (Merchant) request.getAttribute(ATTRIBUTE);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        Optional<Merchant> merchant;
        try {
            merchant = header != null && header.startsWith("Bearer ")
                    ? merchants.authenticate(header.substring("Bearer ".length()))
                    : Optional.empty();
        } catch (CannotGetJdbcConnectionException | CannotCreateTransactionException e) {
            // Overloaded before the request reached a controller: the same answer as inside (ADR 0044).
            response.setHeader("Retry-After", "1");
            problems.write(request, response, ErrorCode.OVERLOADED, ApiExceptionHandler.OVERLOADED_DETAIL);
            return;
        }
        if (merchant.isEmpty()) {
            response.setHeader("WWW-Authenticate", "Bearer");
            problems.write(request, response, ErrorCode.UNAUTHORIZED, "A valid API key is required.");
            return;
        }
        request.setAttribute(ATTRIBUTE, merchant.get());
        chain.doFilter(request, response);
    }
}
