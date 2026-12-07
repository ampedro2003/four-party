package dev.fourparty.processor;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * One throwaway Postgres container for the integration tests, the same image as {@code processor-db} in
 * Compose. {@code @ServiceConnection} points the app's datasource at it. Spring caches the test
 * context, so every test class using {@link IntegrationTest} shares one container and one database.
 */
@TestConfiguration(proxyBeanMethods = false)
class TestcontainersConfiguration {

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgres() {
        return new PostgreSQLContainer("postgres:19-alpine");
    }
}
