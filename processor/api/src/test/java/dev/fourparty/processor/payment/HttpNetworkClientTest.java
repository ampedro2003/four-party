package dev.fourparty.processor.payment;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** The client's one resend after a reset connection (a network pod shutting down, ADR 0038). */
class HttpNetworkClientTest {

    @Test
    void aResetConnectionIsSentAgainOnceAndTheAnswerArrives() throws Exception {
        AtomicInteger connections = new AtomicInteger();
        try (ServerSocket server = new ServerSocket(0)) {
            Thread fake = Thread.ofVirtual().start(() -> {
                try {
                    try (Socket first = server.accept()) { // a pod going away: reset, no answer
                        connections.incrementAndGet();
                        readRequest(first.getInputStream());
                        first.setSoLinger(true, 0);
                    }
                    try (Socket second = server.accept()) {
                        connections.incrementAndGet();
                        readRequest(second.getInputStream());
                        byte[] body = "{\"responseCode\":\"00\"}".getBytes(StandardCharsets.UTF_8);
                        OutputStream out = second.getOutputStream();
                        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n"
                                        + "Content-Length: " + body.length + "\r\n\r\n")
                                .getBytes(StandardCharsets.US_ASCII));
                        out.write(body);
                        out.flush();
                    }
                } catch (IOException ignored) {
                    // the test's assertions say what happened
                }
            });
            HttpNetworkClient client = new HttpNetworkClient(
                    new NetworkProperties(
                            "http://127.0.0.1:" + server.getLocalPort(),
                            "test-key",
                            Duration.ofSeconds(5),
                            Duration.ofSeconds(5),
                            false,
                            Duration.ofSeconds(1)),
                    JsonMapper.builder().build(),
                    Clock.systemUTC(),
                    ObservationRegistry.NOOP,
                    new SimpleMeterRegistry());

            assertThat(client.reverse("msg-1", "msg-0", "TIMEOUT")).isTrue();
            fake.join(Duration.ofSeconds(5));
            assertThat(connections).hasValue(2);
        }
    }

    /** Headers, then as many body bytes as Content-Length says. */
    private static void readRequest(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        while (!head.toString(StandardCharsets.US_ASCII).endsWith("\r\n\r\n")) {
            int b = in.read();
            if (b < 0) {
                return;
            }
            head.write(b);
        }
        int length = head.toString(StandardCharsets.US_ASCII)
                .lines()
                .filter(l -> l.toLowerCase().startsWith("content-length:"))
                .map(l -> Integer.parseInt(l.substring(15).trim()))
                .findFirst()
                .orElse(0);
        in.readNBytes(length);
    }
}
