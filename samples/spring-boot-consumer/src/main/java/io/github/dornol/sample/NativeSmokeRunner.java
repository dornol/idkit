package io.github.dornol.sample;

import io.github.dornol.idkit.IdGenerator;
import io.github.dornol.idkit.encoding.LongIdEncoding;
import io.github.dornol.idkit.flake.FlakeIdParser;
import io.github.dornol.idkit.r2dbc.R2dbcFencedOperationExecutor;
import io.github.dornol.idkit.r2dbc.R2dbcLeaseDialect;
import io.github.dornol.idkit.typeid.TypeIdParser;
import io.github.dornol.idkit.worker.FencedOperationResult;
import io.github.dornol.idkit.worker.WorkerIdLease;
import io.micrometer.core.instrument.MeterRegistry;
import io.r2dbc.spi.ConnectionFactory;
import jakarta.persistence.EntityManagerFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/**
 * Exercises every idkit integration once and fails loudly, so a native image of this sample can be
 * checked end to end: {@code sample.smoke=true} runs it at startup and then exits the process.
 */
@Component
@ConditionalOnProperty(name = "sample.smoke", havingValue = "true")
// Jackson reads the record reflectively; a native image needs it registered (application code, not idkit).
@RegisterReflectionForBinding(OrderView.class)
class NativeSmokeRunner implements ApplicationRunner {
    private final IdGenerator<Long> idGenerator;
    private final ObjectProvider<EntityManagerFactory> entityManagerFactory;
    private final JsonMapper jsonMapper;
    private final MeterRegistry meterRegistry;
    private final ObjectProvider<ConnectionFactory> connectionFactory;
    private final WorkerIdLease lease;
    private final Environment environment;
    private final ConfigurableApplicationContext context;
    private final String backend;

    NativeSmokeRunner(IdGenerator<Long> idGenerator, ObjectProvider<EntityManagerFactory> entityManagerFactory,
                      JsonMapper jsonMapper, MeterRegistry meterRegistry,
                      ObjectProvider<ConnectionFactory> connectionFactory, WorkerIdLease lease,
                      Environment environment, ConfigurableApplicationContext context,
                      @Value("${idkit.backend}") String backend) {
        this.backend = backend.toLowerCase(Locale.ROOT);
        this.idGenerator = idGenerator;
        this.entityManagerFactory = entityManagerFactory;
        this.jsonMapper = jsonMapper;
        this.meterRegistry = meterRegistry;
        this.connectionFactory = connectionFactory;
        this.lease = lease;
        this.environment = environment;
        this.context = context;
    }

    @Override
    public void run(ApplicationArguments args) {
        long generated = idGenerator.nextId();
        check(generated > 0, "generator produced " + generated);

        long id;
        if (backend.equals("r2dbc")) {
            // An R2DBC application has no DataSource and no JPA; check the generator's ids directly.
            check(entityManagerFactory.getIfAvailable() == null, "r2dbc mode must not configure JPA");
            id = idGenerator.nextId();
            checkFlakeLayout(id);
            checkJson(new OrderView(id, "book"), id);
        } else {
            SampleOrder order = persistOrder();
            id = order.getId();
            checkJson(order, id);
        }
        checkMetrics();
        checkWebBinding(id);
        if (backend.equals("r2dbc")) checkR2dbcFencing();

        System.out.println("IDKIT_SMOKE_OK backend=" + backend + " id=" + id);
        // The web server would keep the process alive; the smoke run is over.
        System.exit(SpringApplication.exit(context, () -> 0));
    }

    private SampleOrder persistOrder() {
        var em = entityManagerFactory.getObject().createEntityManager();
        SampleOrder order = new SampleOrder("book");
        try {
            em.getTransaction().begin();
            em.persist(order);
            em.getTransaction().commit();
        } finally {
            em.close();
        }
        checkFlakeLayout(order.getId());
        return order;
    }

    private static void checkFlakeLayout(long id) {
        FlakeIdParser parser = new FlakeIdParser(42, 4, 6, 1L, Instant.EPOCH);
        check(parser.datacenterOf(id) == 1, "id " + id + " does not come from the leased flake generator");
    }

    private void checkJson(Object value, long id) {
        String json = jsonMapper.writeValueAsString(value);
        check(json.contains("\"id\":\"" + id + "\""), "id not serialized as a string: " + json);
        Object read = jsonMapper.readValue(json, value.getClass());
        check(json.equals(jsonMapper.writeValueAsString(read)), "id did not round-trip through JSON: " + json);
    }

    private void checkMetrics() {
        check(meterRegistry.find("idkit.lease." + backend + ".lease.acquired").counter() != null,
            backend + " lease metrics missing");
        check(meterRegistry.find("idkit.generator.clock.regressions").tag("type", "flake").counter() != null,
            "generator metrics missing");
    }

    /** Calls this application's own endpoints, so request binding runs through Spring MVC. */
    private void checkWebBinding(long id) {
        RestClient client = RestClient.create("http://localhost:" + environment.getProperty("local.server.port"));
        String base62 = LongIdEncoding.BASE62.encode(id);
        check(Long.toString(id).equals(get(client, "/orders/" + base62)), "@EncodedId path variable");
        String base32 = LongIdEncoding.CROCKFORD_BASE32.encode(id).toLowerCase(Locale.ROOT);
        check(Long.toString(id).equals(get(client, "/invoices?id=" + base32)), "@EncodedId request parameter");
        expectBadRequest(client, "/orders/not-an-id");

        UUID uuid = UUID.fromString("01890a5d-ac96-774b-bcce-b302099a8057");
        check(("user:" + uuid).equals(get(client, "/users/" + TypeIdParser.encode("user", uuid))), "TypeIdComponents binding");
        expectBadRequest(client, "/users/not_a_typeid");

        String member = SampleIdController.USER_IDS.nextId().value();
        check(member.equals(get(client, "/members/" + member)), "@ValidTypeId accepted the right prefix");
        expectBadRequest(client, "/members/" + TypeIdParser.encode("order", uuid));
    }

    /** Fenced write through Boot's pooled R2DBC ConnectionFactory, with the lease's own fencing token. */
    private void checkR2dbcFencing() {
        String factoryType = connectionFactory.getObject().getClass().getName();
        check(factoryType.equals("io.r2dbc.pool.ConnectionPool"), "R2DBC ConnectionFactory is not pooled: " + factoryType);
        var executor = new R2dbcFencedOperationExecutor(connectionFactory.getObject(), R2dbcLeaseDialect.POSTGRESQL,
            "idkit_sample_fencing", Duration.ofSeconds(5));
        executor.initialize();
        String resource = "sample-" + UUID.randomUUID();
        FencedOperationResult first = executor.executeWithConnection(resource, lease.getFencingToken(),
            connection -> Mono.from(connection.createStatement("SELECT 1").execute())).block(Duration.ofSeconds(10));
        FencedOperationResult again = executor.executeWithConnection(resource, lease.getFencingToken(),
            connection -> Mono.from(connection.createStatement("SELECT 1").execute())).block(Duration.ofSeconds(10));
        check(first == FencedOperationResult.APPLIED, "R2DBC fenced operation was not applied: " + first);
        check(again == FencedOperationResult.REJECTED_STALE, "R2DBC fenced operation accepted a reused token: " + again);
    }

    private static String get(RestClient client, String path) {
        return client.get().uri(path).retrieve().body(String.class);
    }

    private static void expectBadRequest(RestClient client, String path) {
        try {
            String body = get(client, path);
            throw new IllegalStateException("idkit smoke check failed: " + path + " answered " + body);
        } catch (HttpClientErrorException.BadRequest expected) {
            // The binding rejected the value.
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new IllegalStateException("idkit smoke check failed: " + message);
    }
}
