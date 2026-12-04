package io.github.dornol.idkit.hibernate

import io.github.dornol.idkit.IdGenerator
import io.github.dornol.idkit.flake.FlakeIdParser
import io.github.dornol.idkit.flake.SnowflakeIdGenerator
import io.github.dornol.idkit.nanoid.NanoIdGenerator
import io.github.dornol.idkit.ulid.UlidIdGenerator
import io.github.dornol.idkit.ulid.UlidParser
import io.github.dornol.idkit.uuidv7.UuidV7IdGenerator
import io.github.dornol.idkit.uuidv7.UuidV7Parser
import io.github.dornol.idkit.worker.LeasedIdGenerator
import io.github.dornol.idkit.worker.WorkerIdLease
import jakarta.persistence.Entity
import jakarta.persistence.Id
import org.hibernate.Session
import org.hibernate.SessionFactory
import org.hibernate.boot.MetadataSources
import org.hibernate.boot.registry.StandardServiceRegistryBuilder
import org.hibernate.id.IdentifierGenerationException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID

@Entity
class KotlinEntity {
    @Id
    @IdKitGenerated
    var id: Long? = null
    var label: String? = null
}

@Entity
class PrimitiveIntIdEntity {
    @Id
    @IdKitGenerated
    var id: Int = 0
}

@Entity
class PrimitiveShortIdEntity {
    @Id
    @IdKitGenerated
    var id: Short = 0
}

@Entity
class PrimitiveByteIdEntity {
    @Id
    @IdKitGenerated
    var id: Byte = 0
}

/** A sub-interface binds `T`; the generator class itself does not mention `IdGenerator`. */
interface IntIdSource : IdGenerator<Int>

class CountingIntIdSource : IntIdSource {
    private var next = 0
    override fun nextId(): Int = ++next
}

class IdKitGeneratedTest {

    private val factories = mutableListOf<SessionFactory>()

    @AfterEach
    fun closeFactories() = factories.forEach(SessionFactory::close)

    private fun sessionFactory(settings: Map<String, Any>, vararg entities: Class<*>): SessionFactory {
        val registry = StandardServiceRegistryBuilder()
            .applySetting("hibernate.connection.url", "jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1")
            .applySetting("hibernate.hbm2ddl.auto", "create-drop")
            .applySettings(settings)
            .build()
        try {
            val sources = MetadataSources(registry)
            entities.forEach { sources.addAnnotatedClass(it) }
            return sources.buildMetadata().buildSessionFactory().also { factories += it }
        } catch (failure: Throwable) {
            StandardServiceRegistryBuilder.destroy(registry)
            throw failure
        }
    }

    // Explicit close instead of `use`: Session is Closeable in Hibernate 6 but only AutoCloseable
    // in 7, and these tests compiled against 6 also run on 7.
    private fun <R> SessionFactory.tx(block: (Session) -> R): R {
        val session = openSession()
        try {
            val tx = session.beginTransaction()
            try {
                return block(session).also { tx.commit() }
            } catch (failure: Throwable) {
                if (tx.isActive) tx.rollback()
                throw failure
            }
        } finally {
            session.close()
        }
    }

    private fun Throwable.chainMessages(): String =
        generateSequence(this) { it.cause }.joinToString(" | ") { "${it.javaClass.simpleName}: ${it.message}" }

    private fun assertBootFails(settings: Map<String, Any>, entity: Class<*>, vararg fragments: String) {
        val failure = assertThrows<Throwable> { sessionFactory(settings, entity) }
        val messages = failure.chainMessages()
        for (fragment in fragments) assertTrue(messages.contains(fragment), "expected '$fragment' in: $messages")
    }

    // --- version guard ---------------------------------------------------------------------------

    @Test
    fun `tests run against the expected Hibernate line`() {
        val expected = System.getProperty("idkit.expectedHibernateMajor") ?: return
        val version = org.hibernate.Version.getVersionString()
        assertTrue(version.startsWith("$expected."), "expected Hibernate $expected.x but running $version")
    }

    // --- assignment ------------------------------------------------------------------------------

    @Test
    fun `persist assigns a snowflake id from the shared default generator`() {
        val snowflake = SnowflakeIdGenerator(workerId = 9, datacenterId = 4)
        val sf = sessionFactory(IdKitHibernate.settings(snowflake), LongIdEntity::class.java)

        val id = sf.tx { session -> LongIdEntity("first").also(session::persist).id }
        assertNotNull(id)
        val parts = FlakeIdParser.of(snowflake).decompose(id!!)
        assertEquals(9, parts.workerId)
        assertEquals(4, parts.datacenterId)

        val loaded = sf.tx { session -> session.find(LongIdEntity::class.java, id) }
        assertEquals("first", loaded.name)
    }

    @Test
    fun `ids are assigned at persist time, before flush`() {
        val sf = sessionFactory(IdKitHibernate.settings(SnowflakeIdGenerator(1, 1)), LongIdEntity::class.java)
        sf.tx { session ->
            val entity = LongIdEntity("x")
            session.persist(entity)
            assertNotNull(entity.id, "a before-execution generator assigns the id on persist")
        }
    }

    @Test
    fun `many inserts get unique, increasing ids`() {
        val sf = sessionFactory(IdKitHibernate.settings(SnowflakeIdGenerator(2, 0)), LongIdEntity::class.java)
        val ids = sf.tx { session -> (1..500).map { LongIdEntity("n$it").also(session::persist).id!! } }
        assertEquals(500, ids.toSet().size)
        assertEquals(ids.sorted(), ids)
        val count = sf.tx { session ->
            session.createQuery("select count(e) from LongIdEntity e", java.lang.Long::class.java).singleResult
        }
        assertEquals(500L, count.toLong())
    }

    @Test
    fun `primitive long identifiers are supported`() {
        val sf = sessionFactory(IdKitHibernate.settings(SnowflakeIdGenerator(3, 0)), PrimitiveLongIdEntity::class.java)
        val id = sf.tx { session -> PrimitiveLongIdEntity().also(session::persist).id }
        assertTrue(id > 0)
        assertNotNull(sf.tx { session -> session.find(PrimitiveLongIdEntity::class.java, id) })
    }

    @Test
    fun `primitive int, short, and byte identifiers accept generators of the boxed type`() {
        var nextShort: Short = 0
        var nextByte: Byte = 0
        val sf = sessionFactory(
            IdKitHibernate.settings(
                defaultGenerator = null,
                namedGenerators = mapOf(
                    "int" to object : IdGenerator<Int> { override fun nextId(): Int = 41 },
                ),
            ),
            PrimitiveIntIdEntity::class.java,
        )
        assertEquals(41, sf.tx { session -> PrimitiveIntIdEntity().also(session::persist).id })

        val shorts = sessionFactory(
            IdKitHibernate.settings(object : IdGenerator<Short> { override fun nextId(): Short = (++nextShort).toShort() }),
            PrimitiveShortIdEntity::class.java,
        )
        assertEquals(1.toShort(), shorts.tx { session -> PrimitiveShortIdEntity().also(session::persist).id })

        val bytes = sessionFactory(
            IdKitHibernate.settings(object : IdGenerator<Byte> { override fun nextId(): Byte = (++nextByte).toByte() }),
            PrimitiveByteIdEntity::class.java,
        )
        assertEquals(1.toByte(), bytes.tx { session -> PrimitiveByteIdEntity().also(session::persist).id })
        assertNotNull(bytes.tx { session -> session.find(PrimitiveByteIdEntity::class.java, 1.toByte()) })
    }

    @Test
    fun `a primitive identifier is checked against its boxed type at startup`() {
        assertBootFails(
            IdKitHibernate.settings(SnowflakeIdGenerator(1, 0)),
            PrimitiveIntIdEntity::class.java,
            "emits java.lang.Long", "identifier is java.lang.Integer",
        )
        assertBootFails(
            IdKitHibernate.settings(object : IdGenerator<Int> { override fun nextId(): Int = 1 }),
            PrimitiveShortIdEntity::class.java,
            "emits java.lang.Integer", "identifier is java.lang.Short",
        )
    }

    @Test
    fun `the id type bound through a sub-interface is found for the startup check`() {
        val sf = sessionFactory(IdKitHibernate.settings(CountingIntIdSource()), PrimitiveIntIdEntity::class.java)
        assertEquals(1, sf.tx { session -> PrimitiveIntIdEntity().also(session::persist).id })
        assertBootFails(
            IdKitHibernate.settings(CountingIntIdSource()),
            LongIdEntity::class.java,
            "(default)", "${CountingIntIdSource::class.java.name}", "emits java.lang.Integer", "identifier is java.lang.Long",
        )
    }

    @Test
    fun `a type mismatch on a named generator names it in the error`() {
        assertBootFails(
            IdKitHibernate.settings(defaultGenerator = null, namedGenerators = mapOf("orders" to UuidV7IdGenerator())),
            NamedOrderEntity::class.java,
            "generator 'orders'", "emits java.util.UUID", "identifier is java.lang.Long",
            "${NamedOrderEntity::class.java.name}.id",
        )
    }

    @Test
    fun `UUID v7 and ULID identifiers come from named generators`() {
        val settings = IdKitHibernate.settings(
            defaultGenerator = null,
            namedGenerators = mapOf("uuid" to UuidV7IdGenerator(), "ulid" to UlidIdGenerator()),
        )
        val sf = sessionFactory(settings, UuidIdEntity::class.java, StringIdEntity::class.java)
        val (uuid, ulid) = sf.tx { session ->
            UuidIdEntity().also(session::persist).id to StringIdEntity().also(session::persist).id
        }
        assertTrue(UuidV7Parser.isValid(uuid))
        assertTrue(UlidParser.isValid(ulid))
        assertNotNull(sf.tx { session -> session.find(UuidIdEntity::class.java, uuid) })
        assertNotNull(sf.tx { session -> session.find(StringIdEntity::class.java, ulid) })
    }

    @Test
    fun `a named generator is used alongside the default one`() {
        val default = SnowflakeIdGenerator(workerId = 1, datacenterId = 0)
        val orders = SnowflakeIdGenerator(workerId = 2, datacenterId = 0)
        val sf = sessionFactory(
            IdKitHibernate.settings(default, mapOf("orders" to orders)),
            LongIdEntity::class.java,
            NamedOrderEntity::class.java,
        )
        val (plainId, orderId) = sf.tx { session ->
            LongIdEntity("p").also(session::persist).id!! to NamedOrderEntity().also(session::persist).id!!
        }
        val parser = FlakeIdParser.of(default)
        assertEquals(1, parser.workerOf(plainId))
        assertEquals(2, parser.workerOf(orderId))
    }

    @Test
    fun `the only named generator doubles as the default`() {
        val only = SnowflakeIdGenerator(workerId = 7, datacenterId = 0)
        val sf = sessionFactory(IdKitHibernate.settings(null, mapOf("only" to only)), LongIdEntity::class.java)
        val id = sf.tx { session -> LongIdEntity("x").also(session::persist).id!! }
        assertEquals(7, FlakeIdParser.of(only).workerOf(id))
    }

    @Test
    fun `entities share one generator instance rather than a copy each`() {
        val shared = SnowflakeIdGenerator(workerId = 5, datacenterId = 0)
        val sf = sessionFactory(
            IdKitHibernate.settings(shared, mapOf("orders" to shared)),
            LongIdEntity::class.java,
            NamedOrderEntity::class.java,
        )
        val ids = sf.tx { session ->
            (1..50).flatMap {
                listOf(LongIdEntity("a").also(session::persist).id!!, NamedOrderEntity().also(session::persist).id!!)
            }
        }
        // One generator: a single strictly increasing sequence across both entity types.
        assertEquals(ids.sorted(), ids)
        assertEquals(ids.size, ids.toSet().size)
        val direct = shared.nextId()
        assertTrue(direct > ids.last(), "the application sees the same generator state")
    }

    @Test
    fun `getter-annotated identifiers with property access are supported`() {
        val sf = sessionFactory(IdKitHibernate.settings(SnowflakeIdGenerator(6, 0)), PropertyAccessEntity::class.java)
        val id = sf.tx { session -> PropertyAccessEntity().also(session::persist).id }
        assertNotNull(id)
    }

    @Test
    fun `Kotlin entities annotate the backing field`() {
        val sf = sessionFactory(IdKitHibernate.settings(SnowflakeIdGenerator(8, 0)), KotlinEntity::class.java)
        val id = sf.tx { session -> KotlinEntity().apply { label = "k" }.also(session::persist).id }
        assertNotNull(id)
        assertEquals("k", sf.tx { session -> session.find(KotlinEntity::class.java, id).label })
    }

    // --- configuration errors at startup ---------------------------------------------------------

    @Test
    fun `an unknown generator name fails at startup and lists the available names`() {
        assertBootFails(
            IdKitHibernate.settings(SnowflakeIdGenerator(1, 0), mapOf("orders" to SnowflakeIdGenerator(2, 0))),
            MissingNameEntity::class.java,
            "no generator named 'nope'", "[orders]", "MissingNameEntity.id",
        )
    }

    @Test
    fun `missing settings fail at startup`() {
        assertBootFails(emptyMap(), LongIdEntity::class.java, "no default generator", IdKitHibernate.GENERATOR)
    }

    @Test
    fun `an unnamed annotation with several named generators and no default is ambiguous`() {
        assertBootFails(
            IdKitHibernate.settings(null, mapOf("a" to SnowflakeIdGenerator(1, 0), "b" to SnowflakeIdGenerator(2, 0))),
            LongIdEntity::class.java,
            "no default generator", "[a, b]",
        )
    }

    @Test
    fun `a generator whose type is known statically is checked against the identifier type at startup`() {
        assertBootFails(
            IdKitHibernate.settings(SnowflakeIdGenerator(1, 0)),
            MismatchedUuidEntity::class.java,
            "emits java.lang.Long", "identifier is java.util.UUID",
        )
        assertBootFails(
            IdKitHibernate.settings(UuidV7IdGenerator()),
            LongIdEntity::class.java,
            "emits java.util.UUID", "identifier is java.lang.Long",
        )
        assertBootFails(
            IdKitHibernate.settings(NanoIdGenerator()),
            LongIdEntity::class.java,
            "emits java.lang.String",
        )
        assertBootFails(
            IdKitHibernate.settings(object : IdGenerator<UUID> { override fun nextId(): UUID = UUID.randomUUID() }),
            LongIdEntity::class.java,
            "emits java.util.UUID",
        )
    }

    @Test
    fun `malformed settings fail at startup`() {
        assertBootFails(mapOf(IdKitHibernate.GENERATOR to "snowflake"), LongIdEntity::class.java, "must be an IdGenerator")
        assertBootFails(mapOf(IdKitHibernate.GENERATORS to listOf(SnowflakeIdGenerator(1, 0))), LongIdEntity::class.java, "must be a Map")
        assertBootFails(mapOf(IdKitHibernate.GENERATORS to mapOf("x" to "y")), LongIdEntity::class.java, "must map names to IdGenerator", "found x -> java.lang.String")
        assertBootFails(
            mapOf(IdKitHibernate.GENERATORS to mapOf(1 to SnowflakeIdGenerator(1, 0))),
            LongIdEntity::class.java,
            "must map names to IdGenerator", "found 1 -> ${SnowflakeIdGenerator::class.java.name}",
        )
        assertBootFails(mapOf(IdKitHibernate.GENERATORS to mapOf("x" to null)), LongIdEntity::class.java, "found x -> null")
    }

    // --- runtime failures ------------------------------------------------------------------------

    /** Generic wrapper: the emitted type cannot be determined until an id is produced. */
    private class Opaque<T>(private val next: () -> T) : IdGenerator<T> {
        override fun nextId(): T = next()
    }

    @Test
    fun `a generically typed generator is type-checked on insert`() {
        val sf = sessionFactory(IdKitHibernate.settings(Opaque { "not-a-long" }), LongIdEntity::class.java)
        val failure = assertThrows<IdentifierGenerationException> {
            sf.tx { session -> session.persist(LongIdEntity("x")) }
        }
        assertTrue(failure.message!!.contains("produced a java.lang.String"), failure.message)
        assertTrue(failure.message!!.contains("identifier type is java.lang.Long"), failure.message)
    }

    @Test
    fun `a generically typed generator with the right type works`() {
        val snowflake = SnowflakeIdGenerator(4, 0)
        val sf = sessionFactory(IdKitHibernate.settings(Opaque { snowflake.nextId() }), LongIdEntity::class.java)
        assertNotNull(sf.tx { session -> LongIdEntity("x").also(session::persist).id })
    }

    @Test
    fun `a null id is rejected`() {
        val sf = sessionFactory(IdKitHibernate.settings(Opaque<Long?> { null }), LongIdEntity::class.java)
        val failure = assertThrows<IdentifierGenerationException> {
            sf.tx { session -> session.persist(LongIdEntity("x")) }
        }
        assertTrue(failure.message!!.contains("returned null"), failure.message)
    }

    @Test
    fun `a generator that fails closed aborts the insert and keeps its cause`() {
        val lease = object : WorkerIdLease {
            @Volatile var valid = true
            override val workerId = 1
            override val datacenterId = 0
            override val isValid get() = valid
            override fun close() { valid = false }
        }
        val leased = LeasedIdGenerator(SnowflakeIdGenerator(1, 0), lease)
        val sf = sessionFactory(IdKitHibernate.settings(leased), LongIdEntity::class.java)

        assertNotNull(sf.tx { session -> LongIdEntity("ok").also(session::persist).id })
        lease.close()
        val failure = assertThrows<IdentifierGenerationException> {
            sf.tx { session -> session.persist(LongIdEntity("lost")) }
        }
        assertTrue(failure.message!!.contains("LongIdEntity.id"), failure.message)
        assertTrue(failure.cause is IllegalStateException, "cause: ${failure.cause}")
        val count = sf.tx { session ->
            session.createQuery("select count(e) from LongIdEntity e", java.lang.Long::class.java).singleResult
        }
        assertEquals(1L, count.toLong(), "the failed insert was not written")
    }

    // --- settings helper -------------------------------------------------------------------------

    @Test
    fun `settings helper includes only what is given and copies the map`() {
        val generator = SnowflakeIdGenerator(1, 0)
        assertEquals(mapOf(IdKitHibernate.GENERATOR to generator), IdKitHibernate.settings(generator))
        assertEquals(emptyMap<String, Any>(), IdKitHibernate.settings(null))

        val named = mutableMapOf<String, IdGenerator<*>>("a" to generator)
        val settings = IdKitHibernate.settings(null, named)
        named["b"] = generator
        @Suppress("UNCHECKED_CAST")
        val stored = settings[IdKitHibernate.GENERATORS] as Map<String, IdGenerator<*>>
        assertEquals(setOf("a"), stored.keys, "later changes to the caller's map do not leak in")
        assertSame(generator, stored["a"])
    }
}
