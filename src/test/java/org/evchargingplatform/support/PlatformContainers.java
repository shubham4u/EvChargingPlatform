package org.evchargingplatform.support;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The three backing services, started once per JVM and shared by every {@code *IT}.
 * <p>
 * Images match {@code docker-compose.yml}, so the tests run against the same versions as a local
 * stack and CI does not pull a second set.
 * <p>
 * Properties are bound with {@code @DynamicPropertySource} rather than {@code @ServiceConnection}
 * because the Kafka connection-details factory in Spring Boot 3.3 recognises the older
 * {@code org.testcontainers.containers.KafkaContainer}, not the {@code apache/kafka} one used here.
 * Setting the properties works the same on any version of either library.
 * <p>
 * Loaded only from {@code AbstractPlatformIT}'s {@code @DynamicPropertySource}, which Spring calls
 * after {@code @Testcontainers(disabledWithoutDocker = true)} has decided the class can run — so on
 * a machine with no Docker daemon this class is never initialised and no container start is attempted.
 */
final class PlatformContainers {

    private static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
                    .withDatabaseName("ev_charging")
                    .withUsername("ev_charging")
                    .withPassword("ev_charging");

    private static final KafkaContainer KAFKA =
            new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.2"));

    private static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

    static {
        POSTGRES.start();
        KAFKA.start();
        REDIS.start();
    }

    private PlatformContainers() {
    }

    static void register(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);

        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        // The listeners and the outbox relay are both behind this flag, so the Kafka round trip only
        // happens in these tests; the unit suites keep running without a broker.
        registry.add("app.messaging.enabled", () -> true);
        // Each run gets its own consumer group, so a reused container never replays another run's
        // offsets into this one's read models.
        registry.add("app.messaging.consumer-group", () -> "it-" + System.nanoTime());
        registry.add("spring.kafka.consumer.auto-offset-reset", () -> "earliest");
        // Poll the outbox hard: these tests wait on the relay, and the 200 ms default is wasted time.
        registry.add("app.outbox.poll-ms", () -> 50);

        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));

        // Nothing should reach a real OIDC provider; AbstractPlatformIT stubs the decoder as well.
        registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> "http://localhost/realms/test");
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri",
                () -> "http://localhost/realms/test/protocol/openid-connect/certs");

        registry.add("management.tracing.enabled", () -> false);
    }
}
