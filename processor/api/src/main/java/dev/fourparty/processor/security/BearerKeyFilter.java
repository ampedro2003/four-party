package dev.fourparty.processor.security;

import dev.fourparty.processor.error.ErrorCode;
import dev.fourparty.processor.error.ProblemWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Lets through only requests carrying one fixed bearer key, compared in constant time so the response
 * time says nothing about how much of a guess was right (ADR 0021).
 */
public class BearerKeyFilter extends OncePerRequestFilter {

    private final byte[] expected;
    private final ProblemWriter problems;

    public BearerKeyFilter(String key, ProblemWriter problems) {
        this.expected = ("Bearer " + key).getBytes(StandardCharsets.UTF_8);
        this.problems = problems;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        byte[] given = header == null ? new byte[0] : header.getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expected, given)) {
            response.setHeader("WWW-Authenticate", "Bearer");
            problems.write(request, response, ErrorCode.UNAUTHORIZED, "A valid bearer key is required.");
            return;
        }
        chain.doFilter(request, response);
    }
}
