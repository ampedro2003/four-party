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
            "network.bootstrap.enabled=false"
        })
@Import(TestcontainersConfiguration.class)
public @interface IntegrationTest {}
