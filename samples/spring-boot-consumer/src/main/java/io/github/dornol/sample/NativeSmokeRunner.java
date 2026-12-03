package io.github.dornol.sample;

import io.github.dornol.idkit.IdGenerator;
import io.github.dornol.idkit.flake.FlakeIdParser;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.persistence.EntityManagerFactory;
import java.time.Instant;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Exercises every idkit integration once and fails loudly, so a native image of this sample can be
 * checked end to end: {@code sample.smoke=true} runs it at startup.
 */
@Component
@ConditionalOnProperty(name = "sample.smoke", havingValue = "true")
class NativeSmokeRunner implements ApplicationRunner {
    private final IdGenerator<Long> idGenerator;
    private final EntityManagerFactory entityManagerFactory;
    private final JsonMapper jsonMapper;
    private final MeterRegistry meterRegistry;
    private final String backend;

    NativeSmokeRunner(IdGenerator<Long> idGenerator, EntityManagerFactory entityManagerFactory,
                      JsonMapper jsonMapper, MeterRegistry meterRegistry,
                      @Value("${idkit.backend}") String backend) {
        this.backend = backend.toLowerCase(java.util.Locale.ROOT);
        this.idGenerator = idGenerator;
        this.entityManagerFactory = entityManagerFactory;
        this.jsonMapper = jsonMapper;
        this.meterRegistry = meterRegistry;
    }

    @Override
    public void run(ApplicationArguments args) {
        long generated = idGenerator.nextId();
        check(generated > 0, "generator produced " + generated);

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
        FlakeIdParser parser = new FlakeIdParser(42, 4, 6, 1L, Instant.EPOCH);
        check(parser.datacenterOf(id) == 1, "entity id " + id + " does not come from the leased flake generator");

        String json = jsonMapper.writeValueAsString(order);
        check(json.contains("\"id\":\"" + id + "\""), "id not serialized as a string: " + json);
        SampleOrder read = jsonMapper.readValue(json, SampleOrder.class);
        check(read.getId() == id, "id did not round-trip through JSON: " + json);

        check(meterRegistry.find("idkit.lease." + backend + ".lease.acquired").counter() != null,
            backend + " lease metrics missing");
        check(meterRegistry.find("idkit.generator.clock.regressions").tag("type", "flake").counter() != null,
            "generator metrics missing");

        System.out.println("IDKIT_SMOKE_OK backend=" + backend + " id=" + id + " json=" + json);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new IllegalStateException("idkit smoke check failed: " + message);
    }
}
