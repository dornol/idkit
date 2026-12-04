package io.github.dornol.sample;

import io.github.dornol.idkit.IdGenerator;
import io.github.dornol.idkit.r2dbc.R2dbcFencedOperationExecutor;
import io.github.dornol.idkit.r2dbc.R2dbcLeaseDialect;
import io.github.dornol.idkit.r2dbc.R2dbcWorkerIdLeaseStore;
import io.github.dornol.idkit.worker.FencedOperationResult;
import io.github.dornol.idkit.worker.WorkerIdLease;
import io.micrometer.core.instrument.MeterRegistry;
import io.r2dbc.spi.ConnectionFactory;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import reactor.core.publisher.Mono;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
    classes = ConsumerApplication.class,
    properties = {
        "idkit.backend=r2dbc",
        "idkit.r2dbc.auto-initialize=true",
        "idkit.r2dbc.table-name=idkit_sample_r2dbc_lease",
        // An R2DBC-only application: no DataSource, so no JPA either.
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration"
    }
)
class R2dbcConsumerSmokeTest {
    @Container
    static final PostgreSQLContainer POSTGRES =
        new PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("idkit")
            .withUsername("idkit")
            .withPassword("idkit");

    @DynamicPropertySource
    static void postgresProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.r2dbc.url",
            () -> "r2dbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getFirstMappedPort() + "/idkit");
        registry.add("spring.r2dbc.username", POSTGRES::getUsername);
        registry.add("spring.r2dbc.password", POSTGRES::getPassword);
    }

    @Autowired
    private IdGenerator<Long> idGenerator;

    @Autowired
    private R2dbcWorkerIdLeaseStore store;

    @Autowired
    private WorkerIdLease lease;

    @Autowired
    private ConnectionFactory connectionFactory;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private org.springframework.context.ApplicationContext context;

    @Test
    void hasNoDataSourceOrJpa() {
        assertTrue(context.getBeanNamesForType(javax.sql.DataSource.class).length == 0);
        assertTrue(context.getBeanNamesForType(jakarta.persistence.EntityManagerFactory.class).length == 0);
    }

    @Test
    void bootPoolsTheConnectionFactory() {
        // r2dbc-pool is runtime-only, so compare by name; Boot wraps the driver in a ConnectionPool.
        assertEquals("io.r2dbc.pool.ConnectionPool", connectionFactory.getClass().getName());
    }

    @Test
    void leasesThroughR2dbcAndGenerates() {
        assertTrue(idGenerator.nextId() > 0);
        assertEquals("spring-consumer-sample", store.inspect(lease.getWorkerId(), lease.getDatacenterId()).getOwner());
        assertNotNull(meterRegistry.find("idkit.lease.r2dbc.lease.acquired").counter());
    }

    @Test
    void fencesAWriteWithTheLeaseToken() {
        var executor = new R2dbcFencedOperationExecutor(connectionFactory, R2dbcLeaseDialect.POSTGRESQL,
            "idkit_sample_fencing_test", Duration.ofSeconds(5));
        executor.initialize();
        var first = executor.executeWithConnection("account", lease.getFencingToken(),
            connection -> Mono.from(connection.createStatement("SELECT 1").execute())).block(Duration.ofSeconds(10));
        var reused = executor.executeWithConnection("account", lease.getFencingToken(),
            connection -> Mono.from(connection.createStatement("SELECT 1").execute())).block(Duration.ofSeconds(10));
        assertEquals(FencedOperationResult.APPLIED, first);
        assertEquals(FencedOperationResult.REJECTED_STALE, reused);
    }
}
