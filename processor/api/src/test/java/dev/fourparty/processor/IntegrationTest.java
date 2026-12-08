package dev.fourparty.processor;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * Marks a test that starts the whole application on a random port against a real Postgres
 * (Testcontainers). The development merchant is not bootstrapped: each test onboards what it needs.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "logging.level.org.springframework.jdbc.core.JdbcTemplate=debug",
            "processor.bootstrap.enabled=false",
            // Tests call ReversalOutboxWorker.runOnce() themselves; a short timeout keeps them fast.
            "processor.network.outbox-scheduler-enabled=false",
            "processor.network.timeout=PT0.5S",
            "processor.network.clearing-timeout=PT2S",
            // Tests run clearing and settlement intake themselves (ADR 0031).
            "processor.clearing.scheduler-enabled=false",
            "processor.settlement.poll-enabled=false",
            "processor.disputes.poll-enabled=false",
            "processor.webhooks.delivery-enabled=false",
            "processor.webhooks.initial-backoff=PT0S",
            "processor.webhooks.timeout=PT2S"
        })
@Import(TestcontainersConfiguration.class)
public @interface IntegrationTest {}
