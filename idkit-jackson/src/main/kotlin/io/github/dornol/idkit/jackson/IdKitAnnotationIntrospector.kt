package io.github.dornol.idkit.jackson

import tools.jackson.core.Version
import tools.jackson.databind.JavaType
import tools.jackson.databind.cfg.MapperConfig
import tools.jackson.databind.introspect.Annotated
import tools.jackson.databind.introspect.AnnotatedField
import tools.jackson.databind.introspect.AnnotatedMethod
import tools.jackson.databind.introspect.AnnotatedParameter
import tools.jackson.databind.introspect.NopAnnotationIntrospector

/**
 * Maps [JsonStringId] to the string (de)serializers. Inserted ahead of Jackson's own
 * introspector by [IdKitJacksonModule], so it only answers for annotated members and returns
 * `null` — "no opinion" — for everything else.
 */
internal class IdKitAnnotationIntrospector : NopAnnotationIntrospector() {

    override fun version(): Version = Version.unknownVersion()

    override fun findSerializer(config: MapperConfig<*>, a: Annotated): Any? = when (shapeOf(a)) {
        IdShape.SCALAR -> LONG_AS_STRING_SERIALIZER
        IdShape.PRIMITIVE_ARRAY -> LongArrayAsStringsSerializer
        else -> null
    }

    override fun findContentSerializer(config: MapperConfig<*>, a: Annotated): Any? =
        if (shapeOf(a) == IdShape.CONTAINER) LONG_AS_STRING_SERIALIZER else null

    override fun findDeserializer(config: MapperConfig<*>, a: Annotated): Any? {
        val shape = shapeOf(a) ?: return null
        return when (shape) {
            IdShape.SCALAR -> if (valueType(a).isPrimitive) LongIdDeserializer.PRIMITIVE else LongIdDeserializer.BOXED
            IdShape.PRIMITIVE_ARRAY -> LongArrayIdDeserializer
            IdShape.CONTAINER -> null
        }
    }

    override fun findContentDeserializer(config: MapperConfig<*>, a: Annotated): Any? =
        if (shapeOf(a) == IdShape.CONTAINER) LongIdDeserializer.BOXED else null

    private enum class IdShape { SCALAR, PRIMITIVE_ARRAY, CONTAINER }

    /** `null` when [a] is not annotated; throws when it is annotated on an unsupported type. */
    private fun shapeOf(a: Annotated): IdShape? {
        if (!a.hasAnnotation(JsonStringId::class.java)) return null
        val type = valueType(a)
        val raw = type.rawClass
        // `Long::class.java` is the primitive `long` class; `javaObjectType` is `java.lang.Long`.
        return when {
            raw == Long::class.java || raw == Long::class.javaObjectType -> IdShape.SCALAR
            raw == LongArray::class.java -> IdShape.PRIMITIVE_ARRAY
            type.isContainerType && type.contentType?.rawClass == Long::class.javaObjectType -> IdShape.CONTAINER
            // Jackson wraps IllegalArgumentException from (de)serializer construction into an
            // InvalidDefinitionException naming the property.
            else -> throw IllegalArgumentException(
                "@JsonStringId supports Long, long, long[], and collections/arrays/map values of Long; " +
                        "'${a.name}' has type ${type.toCanonical()}",
            )
        }
    }

    /**
     * The type of the value [a] reads or writes. For a setter or other one-argument method that
     * is the parameter type, not the (void) return type Jackson reports for the method itself.
     */
    private fun valueType(a: Annotated): JavaType = when (a) {
        is AnnotatedMethod -> if (a.parameterCount == 1) a.getParameterType(0) else a.type
        is AnnotatedField, is AnnotatedParameter -> a.type
        else -> a.type
    }
}
