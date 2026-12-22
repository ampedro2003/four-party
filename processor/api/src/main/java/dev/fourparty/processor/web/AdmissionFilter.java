package dev.fourparty.processor.web;

import dev.fourparty.processor.error.ApiExceptionHandler;
import dev.fourparty.processor.error.ErrorCode;
import dev.fourparty.processor.error.ProblemWriter;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Admission control for authorizations (ADR 0044). An authorization holds a request thread for as long
 * as the network takes to answer, up to 5 s. Above the knee they piled up until every one of Tomcat's
 * threads was waiting on the network, and captures and cancels, which never call it, queued behind them
 * for seconds. At most {@code max-concurrent-authorizations} run at once; one more is answered
 * {@code 503 OVERLOADED} at once, before it touches the database. That also bounds what this processor
 * sends to the network and the issuers behind it, so a spike here doesn't become a queue there.
 *
 * <p>Runs before Spring Security, so a shed request costs no API key lookup either.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class AdmissionFilter extends OncePerRequestFilter {

    private final Semaphore authorizations;
    private final ProblemWriter problems;
    private final Counter shed;

    public AdmissionFilter(
            @Value("${processor.admission.max-concurrent-authorizations:64}") int maxConcurrent,
            ProblemWriter problems,
            MeterRegistry meters) {
        this.authorizations = new Semaphore(maxConcurrent);
        this.problems = problems;
        this.shed = Counter.builder("processor.authorizations.shed")
                .description("Authorizations answered 503 OVERLOADED because too many were already running")
                .register(meters);
        Gauge.builder("processor.authorizations.running", () -> maxConcurrent - authorizations.availablePermits())
                .description("Authorizations running now, at most processor.admission.max-concurrent-authorizations")
                .register(meters);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !("POST".equals(request.getMethod()) && "/v1/payments".equals(request.getRequestURI()));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!authorizations.tryAcquire()) {
            shed.increment();
            response.setHeader("Retry-After", "1");
            problems.write(request, response, ErrorCode.OVERLOADED, ApiExceptionHandler.OVERLOADED_DETAIL);
            return;
        }
        try {
            chain.doFilter(request, response);
        } finally {
            authorizations.release();
        }
    }
}
