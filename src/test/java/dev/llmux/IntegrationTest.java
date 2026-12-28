package dev.llmux;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Base class for tests that need the real database and Redis.
 * Containers start once per test run and are shared by every subclass.
 */
@SpringBootTest
public class IntegrationTest {
    // Same images as docker-compose.yml, so tests run against what dev runs
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    // GenericContainer doesn't say what it is, so name = "redis" tells Boot
    @ServiceConnection(name = "redis")
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.4-alpine")
            .withExposedPorts(6379);

    @ServiceConnection
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.4.0");

    static {
        POSTGRES.start();
        REDIS.start();
        KAFKA.start();
    }
}
