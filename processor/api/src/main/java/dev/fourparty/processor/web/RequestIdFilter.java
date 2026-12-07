package dev.fourparty.processor.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Puts a {@code Request-Id} on every response (conventions §10) and on every log line of the request.
 * The client's own value is echoed if it looks safe; otherwise a new UUID is used.
 *
 * <p>Runs first, before Spring Security, so even a {@code 401} carries the header.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestIdFilter extends OncePerRequestFilter {

    public static final String HEADER = "Request-Id";
    static final String MDC_KEY = "requestId";

    /** Short and log-safe: no spaces, quotes or line breaks a client could use to forge log lines. */
    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9._:-]{1,128}");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String fromClient = request.getHeader(HEADER);
        String requestId = fromClient != null && SAFE.matcher(fromClient).matches()
                ? fromClient
                : UUID.randomUUID().toString();

        response.setHeader(HEADER, requestId);
        MDC.put(MDC_KEY, requestId);
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove(MDC_KEY); // threads are pooled: don't leak the id into the next request
        }
    }
}
