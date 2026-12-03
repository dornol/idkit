package io.github.dornol.idkit.jackson

import tools.jackson.core.Version
import tools.jackson.databind.module.SimpleDeserializers
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.module.SimpleSerializers

/**
 * Jackson 3 (`tools.jackson`) module that serializes `Long` ids as JSON strings so JavaScript clients do not lose
 * precision above `2^53 - 1`.
 *
 * By default only properties annotated with [JsonStringId] are affected:
 *
 * ```kotlin
 * val mapper = JsonMapper.builder().addModule(IdKitJacksonModule()).build()
 *
 * class OrderDto(@get:JsonStringId val id: Long, val quantity: Long)
 * mapper.writeValueAsString(OrderDto(1846082910928265216, 3))
 * // {"id":"1846082910928265216","quantity":3}
 * ```
 *
 * With [allLongsAsStrings] every `Long`, `long`, and `long[]` value the mapper handles is written
 * as a string and read back from a string or number, using the same strict rules as
 * [JsonStringId]. Use it when an API serves only JavaScript clients and every `Long` is an id;
 * otherwise annotate the id properties and leave counters and sizes as numbers.
 *
 * The module is deliberately **not** registered for `MapperBuilder.findAndAddModules()`: Spring
 * Boot 4 calls that by default, which would apply the module even with `idkit.jackson.enabled=false`.
 * Add it explicitly, or let `idkit-spring-boot-autoconfigure` register it.
 *
 * @param allLongsAsStrings apply the string representation to every `Long` value, not only
 *   annotated properties.
 * @since 4.0.0
 */
class IdKitJacksonModule @JvmOverloads constructor(
    val allLongsAsStrings: Boolean = false,
) : SimpleModule(
    "IdKitJacksonModule",
    Version.unknownVersion(),
    // Instances with different settings must not replace each other when both are added to one
    // mapper builder (modules are keyed by registration id); identical ones may.
    "${IdKitJacksonModule::class.java.name}(allLongsAsStrings=$allLongsAsStrings)",
) {

    init {
        if (allLongsAsStrings) {
            setSerializers(
                SimpleSerializers().apply {
                    addSerializer(Long::class.javaObjectType, LONG_AS_STRING_SERIALIZER)
                    addSerializer(Long::class.javaPrimitiveType, LONG_AS_STRING_SERIALIZER)
                    addSerializer(LongArray::class.java, LongArrayAsStringsSerializer)
                },
            )
            setDeserializers(
                SimpleDeserializers().apply {
                    addDeserializer(Long::class.javaObjectType, LongIdDeserializer.BOXED)
                    addDeserializer(Long::class.javaPrimitiveType!!, LongIdDeserializer.PRIMITIVE)
                    addDeserializer(LongArray::class.java, LongArrayIdDeserializer)
                },
            )
        }
    }

    override fun setupModule(context: SetupContext) {
        super.setupModule(context)
        context.insertAnnotationIntrospector(IdKitAnnotationIntrospector())
    }
}
