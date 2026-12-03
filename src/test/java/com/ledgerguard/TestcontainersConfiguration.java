package com.ledgerguard;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Starts a real, throwaway PostgreSQL in Docker for tests.
 *
 * <p>{@code @ServiceConnection} points the application's DataSource (and so Flyway) at this
 * container instead of the docker-compose database in application.properties. Because the
 * container is a Spring bean, test classes that share a context configuration share one container.
 */
@TestConfiguration(proxyBeanMethods = false)
class TestcontainersConfiguration {

    /** Keep in sync with the image in docker-compose.yml. */
    static final String POSTGRES_IMAGE = "postgres:18.7-alpine";

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgresContainer() {
        return new PostgreSQLContainer(DockerImageName.parse(POSTGRES_IMAGE));
    }
}
