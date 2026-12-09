package org.alim.product;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Base class for tests against a real PostgreSQL (same major version as docker-compose.yml). Flyway migrates the
 * container and Hibernate validates the mapping ({@code ddl-auto: validate}), exactly as in production.
 * <p>
 * The server runs in a non-UTC time zone on purpose, so timestamp handling that silently depended on UTC would fail.
 * <p>
 * Skipped (not failed) when Docker isn't available, so {@code ./gradlew test} still works without Docker. CI must run
 * with Docker so these tests actually execute.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers(disabledWithoutDocker = true)
public abstract class PostgresIntegrationTest {

    public static final String SERVER_TIME_ZONE = "Asia/Dhaka";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
            .withCommand("postgres", "-c", "timezone=" + SERVER_TIME_ZONE);
}
