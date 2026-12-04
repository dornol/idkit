package io.github.dornol.idkit.spring.boot

import io.r2dbc.pool.ConnectionPool
import io.r2dbc.pool.ConnectionPoolConfiguration
import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactories
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.ConnectionFactoryMetadata
import io.r2dbc.spi.Wrapped
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.reactivestreams.Publisher
import org.springframework.r2dbc.connection.TransactionAwareConnectionFactoryProxy
import java.time.Duration

class R2dbcPoolDetectionTest {

    private val driver: ConnectionFactory = ConnectionFactories.get("r2dbc:h2:mem:///idkit_pool_detection")
    private val pools = mutableListOf<ConnectionPool>()

    private fun pool(factory: ConnectionFactory = driver) =
        ConnectionPool(ConnectionPoolConfiguration.builder(factory).build()).also { pools += it }

    @AfterEach
    fun disposePools() {
        pools.forEach { it.disposeLater().block(Duration.ofSeconds(5)) }
    }

    /** A delegating factory that unwraps to whatever [target] returns. */
    private class Wrapper(private val target: () -> Any?) : ConnectionFactory, Wrapped<Any?> {
        override fun create(): Publisher<out Connection> = error("not used")
        override fun getMetadata(): ConnectionFactoryMetadata = ConnectionFactoryMetadata { "wrapper" }
        override fun unwrap(): Any? = target()
    }

    private class CustomPool(configuration: ConnectionPoolConfiguration) : ConnectionPool(configuration)

    @Test
    fun `a driver factory is not pooled`() {
        assertThat(R2dbcPoolDetection.isPooled(driver)).isFalse()
    }

    @Test
    fun `an r2dbc-pool ConnectionPool is pooled`() {
        assertThat(R2dbcPoolDetection.isPooled(pool())).isTrue()
    }

    @Test
    fun `a ConnectionPool subclass is pooled`() {
        val custom = CustomPool(ConnectionPoolConfiguration.builder(driver).build())
        try {
            assertThat(R2dbcPoolDetection.isPooled(custom)).isTrue()
        } finally {
            custom.dispose()
        }
    }

    @Test
    fun `wrappers are seen through`() {
        assertThat(R2dbcPoolDetection.isPooled(TransactionAwareConnectionFactoryProxy(pool()))).isTrue()
        assertThat(R2dbcPoolDetection.isPooled(TransactionAwareConnectionFactoryProxy(driver))).isFalse()
        val pooled = pool()
        assertThat(R2dbcPoolDetection.isPooled(Wrapper { Wrapper { pooled } })).isTrue()
    }

    @Test
    fun `a pool wrapping a driver is pooled, a driver behind a wrapper is not`() {
        assertThat(R2dbcPoolDetection.isPooled(pool(TransactionAwareConnectionFactoryProxy(driver)))).isTrue()
        assertThat(R2dbcPoolDetection.isPooled(Wrapper { driver })).isFalse()
    }

    @Test
    fun `odd wrappers end the search instead of looping`() {
        assertThat(R2dbcPoolDetection.isPooled(Wrapper { null })).isFalse()
        assertThat(R2dbcPoolDetection.isPooled(Wrapper { "not a factory" })).isFalse()
        lateinit var self: Wrapper
        self = Wrapper { self }
        assertThat(R2dbcPoolDetection.isPooled(self)).isFalse()
        lateinit var a: Wrapper
        val b = Wrapper { a }
        a = Wrapper { b }
        assertThat(R2dbcPoolDetection.isPooled(a)).isFalse()
    }

    @Test
    fun `a pool deeper than the unwrap limit is not found`() {
        val pooled = pool()
        var factory: ConnectionFactory = pooled
        repeat(16) { val inner = factory; factory = Wrapper { inner } }
        assertThat(R2dbcPoolDetection.isPooled(factory)).isFalse()
        var shallower: ConnectionFactory = pooled
        repeat(15) { val inner = shallower; shallower = Wrapper { inner } }
        assertThat(R2dbcPoolDetection.isPooled(shallower)).isTrue()
    }
}
