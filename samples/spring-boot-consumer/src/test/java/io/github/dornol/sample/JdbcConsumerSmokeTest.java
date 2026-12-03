package io.github.dornol.sample;

import io.github.dornol.idkit.IdGenerator;
import io.github.dornol.idkit.flake.FlakeIdParser;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.persistence.EntityManagerFactory;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
    classes = ConsumerApplication.class,
    properties = {
        "idkit.backend=jdbc",
        "idkit.jdbc.auto-initialize=true",
        "idkit.jdbc.table-name=idkit_sample_jdbc_lease",
        "spring.jpa.hibernate.ddl-auto=create-drop"
    }
)
class JdbcConsumerSmokeTest {
    @Container
    static final PostgreSQLContainer POSTGRES =
        new PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("idkit")
            .withUsername("idkit")
            .withPassword("idkit");

    @DynamicPropertySource
    static void postgresProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private IdGenerator<Long> idGenerator;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private MeterRegistry meterRegistry;

    @Test
    void leaseMetricsAreRegisteredWithBootsMeterRegistry() {
        assertTrue(meterRegistry.find("idkit.lease.jdbc.lease.acquired").counter() != null,
            "JDBC lease metrics must reach Spring Boot's MeterRegistry");
        assertTrue(meterRegistry.find("idkit.generator.clock.regressions").tag("type", "flake").counter() != null,
            "generator event metrics must reach Spring Boot's MeterRegistry");
    }

    @Test
    void injectsAndGeneratesLongId() {
        assertTrue(idGenerator.nextId() > 0);
    }

    @Test
    void entityIdComesFromTheLeasedGeneratorAndSerializesAsString() {
        var em = entityManagerFactory.createEntityManager();
        SampleOrder order = new SampleOrder("book");
        try {
            em.getTransaction().begin();
            em.persist(order);
            em.getTransaction().commit();
        } finally {
            em.close();
        }
        long id = order.getId();
        // application.yml: flake layout 42/4/6, datacenter 1.
        FlakeIdParser parser = new FlakeIdParser(42, 4, 6, 1L, java.time.Instant.EPOCH);
        assertEquals(1, parser.datacenterOf(id));
        assertTrue(id > (1L << 53), "a current id exceeds JavaScript's safe integer range");

        String json = jsonMapper.writeValueAsString(order);
        assertTrue(json.contains("\"id\":\"" + id + "\""), json);
    }
}
