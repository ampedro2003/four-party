package dev.fourparty.network;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * Marks a test that starts the whole application on a random port against a real Postgres
 * (Testcontainers). Development members are not bootstrapped: each test registers what it needs.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "logging.level.org.springframework.jdbc.core.JdbcTemplate=debug",
            "network.bootstrap.enabled=false",
            // Tests call the outbox workers' runOnce() themselves; a short timeout keeps them fast.
            "network.routing.outbox-scheduler-enabled=false",
            "network.clearing.outbox-scheduler-enabled=false",
            "network.settlement.outbox-scheduler-enabled=false",
            "network.disputes.scheduler-enabled=false",
            "network.settlement.cutoff-cron=-",
            "network.routing.issuer-timeout=PT0.5S"
        })
@Import(TestcontainersConfiguration.class)
public @interface IntegrationTest {}
