package dev.fourparty.neobank;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * Marks a test that starts the whole application on a random port against a real Postgres
 * (Testcontainers). SQL logging is on so that unexpected queries (Hibernate N+1, surprise flushes)
 * show up in test output (ADR 0004).
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "logging.level.org.hibernate.SQL=debug",
            "logging.level.org.springframework.jdbc.core.JdbcTemplate=debug",
            // Tests call VerificationJob directly instead of waiting for the scheduler.
            "neobank.verification.scheduler-enabled=false",
            // Likewise the operations worker: tests call OperationWorker.runOnce() when they want a step.
            "neobank.operations.scheduler-enabled=false",
            "neobank.clearing.expiry-scheduler-enabled=false",
            "neobank.disputes.scheduler-enabled=false",
            // The fake bank answers at once; tests that need time to pass move its timestamps instead.
            "neobank.fake-bank.settle-delay=PT0S",
            "neobank.fake-bank.return-delay=PT0S",
            "neobank.fake-card.approve-delay=PT0S",
            "neobank.operations.return-window=PT1H",
            "neobank.sandbox.late-answer=PT0.3S"
        })
@Import(TestcontainersConfiguration.class)
public @interface IntegrationTest {}
