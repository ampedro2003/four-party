package dev.fourparty.processor.web;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.processor.error.ProblemWriter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

/** At most N authorizations at once; the next is 503 OVERLOADED at once (ADR 0044). */
class AdmissionFilterTest {

    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final AdmissionFilter filter =
            new AdmissionFilter(1, new ProblemWriter(JsonMapper.builder().build()), meters);

    @Test
    void anAuthorizationBeyondTheLimitIsShedAtOnce() throws Exception {
        MockHttpServletResponse second = new MockHttpServletResponse();
        MockHttpServletResponse first = new MockHttpServletResponse();

        // While the first authorization is still running, a second one arrives.
        filter.doFilter(authorization(), first, (request, response) -> {
            try {
                filter.doFilter(authorization(), second, new MockFilterChain());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        assertThat(first.getStatus()).isEqualTo(200);
        assertThat(second.getStatus()).isEqualTo(503);
        assertThat(second.getHeader("Retry-After")).isEqualTo("1");
        assertThat(second.getContentAsString()).contains("\"code\":\"OVERLOADED\"");
        assertThat(meters.counter("processor.authorizations.shed").count()).isEqualTo(1);
    }

    @Test
    void aFinishedAuthorizationFreesItsPlace() throws Exception {
        filter.doFilter(authorization(), new MockHttpServletResponse(), new MockFilterChain());
        MockHttpServletResponse next = new MockHttpServletResponse();

        filter.doFilter(authorization(), next, new MockFilterChain());

        assertThat(next.getStatus()).isEqualTo(200);
        assertThat(meters.counter("processor.authorizations.shed").count()).isZero();
    }

    @Test
    void capturesAndReadsAreNotCounted() throws Exception {
        MockHttpServletResponse capture = new MockHttpServletResponse();

        filter.doFilter(authorization(), new MockHttpServletResponse(), (request, response) -> {
            try {
                filter.doFilter(
                        new MockHttpServletRequest("POST", "/v1/payments/pay_1/capture"),
                        capture,
                        new MockFilterChain());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        assertThat(capture.getStatus()).isEqualTo(200);
    }

    private static MockHttpServletRequest authorization() {
        return new MockHttpServletRequest("POST", "/v1/payments");
    }
}
