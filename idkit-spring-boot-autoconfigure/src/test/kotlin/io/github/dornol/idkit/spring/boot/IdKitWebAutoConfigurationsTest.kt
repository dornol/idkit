package io.github.dornol.idkit.spring.boot

import io.github.dornol.idkit.encoding.EncodedId
import io.github.dornol.idkit.encoding.LongIdEncoding
import io.github.dornol.idkit.typeid.TypeIdComponents
import io.github.dornol.idkit.typeid.TypeIdGenerator
import io.github.dornol.idkit.typeid.TypeIdParser
import io.github.dornol.idkit.validation.ValidTypeId
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner
import org.springframework.boot.test.context.runner.WebApplicationContextRunner
import org.springframework.boot.webflux.autoconfigure.WebFluxAutoConfiguration
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.MethodParameter
import org.springframework.core.convert.ConversionFailedException
import org.springframework.core.convert.ConversionService
import org.springframework.core.convert.TypeDescriptor
import org.springframework.format.support.DefaultFormattingConversionService
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.context.WebApplicationContext
import org.springframework.web.reactive.config.WebFluxConfigurer
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import java.util.UUID

class IdKitWebAutoConfigurationsTest {

    private val servletRunner = WebApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(WebMvcAutoConfiguration::class.java, IdKitWebMvcAutoConfiguration::class.java))

    private val reactiveRunner = ReactiveWebApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(WebFluxAutoConfiguration::class.java, IdKitWebFluxAutoConfiguration::class.java))

    private val id = 1849239127311806464L
    private val base62 = LongIdEncoding.BASE62.encode(id)
    private val base32 = LongIdEncoding.CROCKFORD_BASE32.encode(id)

    @RestController
    class IdController {
        @GetMapping("/orders/{id}")
        fun order(@PathVariable("id") @EncodedId id: Long): String = "order=$id"

        @GetMapping("/boxed/{id}")
        fun boxed(@PathVariable("id") @EncodedId(LongIdEncoding.CROCKFORD_BASE32) id: Long?): String = "boxed=$id"

        @GetMapping("/search")
        fun search(@RequestParam("after") @EncodedId after: Long): String = "after=$after"

        @GetMapping("/plain/{id}")
        fun plain(@PathVariable("id") id: Long): String = "plain=$id"

        @GetMapping("/users/{id}")
        fun user(@PathVariable("id") id: TypeIdComponents): String = "${id.prefix}:${id.uuid}"

        @GetMapping("/members/{id}")
        fun member(@PathVariable("id") @ValidTypeId(prefixes = ["user"]) id: String): String = "member=$id"
    }

    @Configuration(proxyBeanMethods = false)
    class ControllerConfiguration {
        @Bean
        fun idController() = IdController()
    }

    private fun mockMvc(context: WebApplicationContext): MockMvc = MockMvcBuilders.webAppContextSetup(context).build()

    // --- Conditions ----------------------------------------------------------------------------

    @Test
    fun `registers a WebMvcConfigurer in a servlet application`() {
        servletRunner.run { context ->
            assertThat(context).hasBean("idKitWebMvcConfigurer")
            assertThat(context).doesNotHaveBean("idKitWebFluxConfigurer")
        }
    }

    @Test
    fun `registers a WebFluxConfigurer in a reactive application`() {
        reactiveRunner.run { context ->
            assertThat(context).hasBean("idKitWebFluxConfigurer")
            assertThat(context).doesNotHaveBean("idKitWebMvcConfigurer")
        }
    }

    @Test
    fun `registers nothing outside a web application`() {
        ApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(IdKitWebMvcAutoConfiguration::class.java, IdKitWebFluxAutoConfiguration::class.java),
            )
            .run { context ->
                assertThat(context).doesNotHaveBean(WebMvcConfigurer::class.java)
                assertThat(context).doesNotHaveBean(WebFluxConfigurer::class.java)
            }
    }

    @Test
    fun `idkit web enabled false turns the registration off`() {
        servletRunner.withPropertyValues("idkit.web.enabled=false").run { context ->
            assertThat(context).doesNotHaveBean("idKitWebMvcConfigurer")
            val conversion = context.getBean("mvcConversionService", ConversionService::class.java)
            assertThat(conversion.canConvert(String::class.java, TypeIdComponents::class.java)).isFalse()
        }
        reactiveRunner.withPropertyValues("idkit.web.enabled=false").run { context ->
            assertThat(context).doesNotHaveBean("idKitWebFluxConfigurer")
        }
    }

    // --- Spring MVC ----------------------------------------------------------------------------

    @Test
    fun `MVC binds an EncodedId path variable and request parameter`() {
        servletRunner.withUserConfiguration(ControllerConfiguration::class.java).run { context ->
            val mvc = mockMvc(context)
            mvc.get("/orders/$base62").andExpect { status { isOk() }; content { string("order=$id") } }
            mvc.get("/boxed/$base32").andExpect { status { isOk() }; content { string("boxed=$id") } }
            mvc.get("/boxed/${base32.lowercase()}").andExpect { status { isOk() }; content { string("boxed=$id") } }
            mvc.get("/search") { param("after", base62) }.andExpect { content { string("after=$id") } }
        }
    }

    @Test
    fun `MVC answers 400 for a malformed encoded id`() {
        servletRunner.withUserConfiguration(ControllerConfiguration::class.java).run { context ->
            val mvc = mockMvc(context)
            mvc.get("/orders/not-an-id").andExpect { status { isBadRequest() } }
            mvc.get("/orders/zzzzzzzzzzz").andExpect { status { isBadRequest() } }
            mvc.get("/boxed/$base62").andExpect { status { isBadRequest() } }
        }
    }

    @Test
    fun `MVC falls back to decimal digits that are not a valid encoding`() {
        servletRunner.withUserConfiguration(ControllerConfiguration::class.java).run { context ->
            val mvc = mockMvc(context)
            // Spring's data binder retries a failed conversion with its default number editor.
            mvc.get("/orders/$id").andExpect { status { isOk() }; content { string("order=$id") } }
            // An 11-digit decimal string is a valid BASE62 value, and the encoding wins.
            val elevenDigits = "12345678901"
            mvc.get("/orders/$elevenDigits")
                .andExpect { content { string("order=${LongIdEncoding.BASE62.decode(elevenDigits)}") } }
        }
    }

    @Test
    fun `MVC leaves Long parameters without EncodedId as decimal`() {
        servletRunner.withUserConfiguration(ControllerConfiguration::class.java).run { context ->
            mockMvc(context).get("/plain/$id").andExpect { status { isOk() }; content { string("plain=$id") } }
            mockMvc(context).get("/plain/$base62").andExpect { status { isBadRequest() } }
        }
    }

    @Test
    fun `MVC binds a TypeID path variable to TypeIdComponents`() {
        val uuid = UUID.fromString("01890a5d-ac96-774b-bcce-b302099a8057")
        val typeId = TypeIdParser.encode("user", uuid)
        servletRunner.withUserConfiguration(ControllerConfiguration::class.java).run { context ->
            val mvc = mockMvc(context)
            mvc.get("/users/$typeId").andExpect { status { isOk() }; content { string("user:$uuid") } }
            mvc.get("/users/user_${typeId.substringAfter('_').uppercase()}").andExpect { status { isBadRequest() } }
            mvc.get("/users/not_a_typeid").andExpect { status { isBadRequest() } }
        }
    }

    @Test
    fun `ValidTypeId restricts a controller parameter's prefix`() {
        servletRunner.withUserConfiguration(ControllerConfiguration::class.java).run { context ->
            val mvc = mockMvc(context)
            val user = TypeIdGenerator("user").nextId()
            mvc.get("/members/$user").andExpect { status { isOk() }; content { string("member=$user") } }
            mvc.get("/members/${TypeIdGenerator("order").nextId()}").andExpect { status { isBadRequest() } }
        }
    }

    @Test
    fun `Boot's MVC conversion service prints an EncodedId value`() {
        servletRunner.run { context ->
            val conversion = context.getBean("mvcConversionService", ConversionService::class.java)
            val target = encodedParameter("order")
            assertThat(conversion.convert(id, TypeDescriptor.valueOf(Long::class.javaObjectType), target)).isEqualTo(id)
            assertThat(conversion.convert(id, target, TypeDescriptor.valueOf(String::class.java))).isEqualTo(base62)
            assertThat(conversion.convert(base62, TypeDescriptor.valueOf(String::class.java), target)).isEqualTo(id)
        }
    }

    // --- WebFlux -------------------------------------------------------------------------------

    @Test
    fun `WebFlux binds EncodedId and TypeID values`() {
        reactiveRunner.withUserConfiguration(ControllerConfiguration::class.java).run { context ->
            val client = WebTestClient.bindToApplicationContext(context).build()
            client.get().uri("/orders/$base62").exchange()
                .expectStatus().isOk.expectBody(String::class.java).isEqualTo("order=$id")
            client.get().uri("/search?after=$base62").exchange()
                .expectStatus().isOk.expectBody(String::class.java).isEqualTo("after=$id")
            client.get().uri("/orders/not-an-id").exchange().expectStatus().isBadRequest
            val typeId = TypeIdGenerator("user").nextId()
            client.get().uri("/users/$typeId").exchange()
                .expectStatus().isOk.expectBody(String::class.java)
                .isEqualTo("user:${TypeIdParser.uuidOf(typeId)}")
        }
    }

    // --- Formatters without Boot ---------------------------------------------------------------

    @Test
    fun `IdKitFormatters registers on any FormatterRegistry`() {
        val conversion = DefaultFormattingConversionService().also(IdKitFormatters::register)
        val target = encodedParameter("order")
        val string = TypeDescriptor.valueOf(String::class.java)
        assertThat(conversion.convert(base62, string, target)).isEqualTo(id)
        assertThat(conversion.convert(id, target, string)).isEqualTo(base62)
        assertThat(conversion.convert(base32, string, encodedParameter("boxed"))).isEqualTo(id)
        assertThat(conversion.convert("", string, encodedParameter("boxed"))).isNull()

        val components = TypeIdComponents("user", UUID.fromString("01890a5d-ac96-774b-bcce-b302099a8057"))
        val typeId = TypeIdParser.encode(components.prefix, components.uuid)
        assertThat(conversion.convert(typeId, TypeIdComponents::class.java)).isEqualTo(components)
        assertThat(conversion.convert(components, String::class.java)).isEqualTo(typeId)
    }

    @Test
    fun `a malformed value fails conversion with the decoding error`() {
        val conversion = DefaultFormattingConversionService().also(IdKitFormatters::register)
        assertThatThrownBy {
            conversion.convert("bad", TypeDescriptor.valueOf(String::class.java), encodedParameter("order"))
        }.isInstanceOf(ConversionFailedException::class.java).rootCause().hasMessageContaining("BASE62")
        assertThatThrownBy { conversion.convert("User_x", TypeIdComponents::class.java) }
            .isInstanceOf(ConversionFailedException::class.java)
    }

    @Test
    fun `EncodedIdFormatterFactory supports Long and long`() {
        assertThat(EncodedIdFormatterFactory().fieldTypes)
            .containsExactlyInAnyOrder(Long::class.java, Long::class.javaObjectType)
    }

    private fun encodedParameter(methodName: String): TypeDescriptor {
        val method = IdController::class.java.methods.single { it.name == methodName }
        return TypeDescriptor(MethodParameter(method, 0))
    }
}
