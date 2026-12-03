package io.github.dornol.idkit.spring.boot

import io.github.dornol.idkit.encoding.EncodedId
import io.github.dornol.idkit.encoding.LongIdEncoding
import io.github.dornol.idkit.typeid.TypeIdComponents
import io.github.dornol.idkit.typeid.TypeIdParser
import java.util.Locale
import org.springframework.core.convert.converter.Converter
import org.springframework.format.AnnotationFormatterFactory
import org.springframework.format.Formatter
import org.springframework.format.FormatterRegistry
import org.springframework.format.Parser
import org.springframework.format.Printer

/**
 * Spring conversion support for idkit types:
 *
 *  - [EncodedIdFormatterFactory] binds `@EncodedId` `Long` / `long` values from their encoded text.
 *  - [StringToTypeIdComponentsConverter] / [TypeIdComponentsToStringConverter] bind TypeIDs to
 *    [TypeIdComponents].
 *
 * Spring Boot applications get these through `IdKitWebMvcAutoConfiguration` /
 * `IdKitWebFluxAutoConfiguration`; call [register] to add them to any other `FormatterRegistry`.
 *
 * @since 4.0.0
 */
object IdKitFormatters {
    /** Adds every idkit formatter and converter to [registry]. */
    @JvmStatic
    fun register(registry: FormatterRegistry) {
        registry.addFormatterForFieldAnnotation(EncodedIdFormatterFactory())
        registry.addConverter(StringToTypeIdComponentsConverter())
        registry.addConverter(TypeIdComponentsToStringConverter())
    }
}

/**
 * Formats `@EncodedId` `Long` / `long` fields and parameters with the annotation's
 * [LongIdEncoding]. A malformed value fails conversion, which Spring MVC and WebFlux report as
 * `400 Bad Request`.
 *
 * @since 4.0.0
 */
class EncodedIdFormatterFactory : AnnotationFormatterFactory<EncodedId> {
    override fun getFieldTypes(): Set<Class<*>> = setOf(Long::class.java, Long::class.javaObjectType)

    override fun getPrinter(annotation: EncodedId, fieldType: Class<*>): Printer<*> = formatter(annotation.value)

    override fun getParser(annotation: EncodedId, fieldType: Class<*>): Parser<*> = formatter(annotation.value)

    private fun formatter(encoding: LongIdEncoding): Formatter<Long> = formatters.getValue(encoding)

    private class EncodedIdFormatter(private val encoding: LongIdEncoding) : Formatter<Long> {
        override fun print(value: Long, locale: Locale): String = encoding.encode(value)

        override fun parse(text: String, locale: Locale): Long = encoding.decode(text)
    }

    private companion object {
        val formatters: Map<LongIdEncoding, Formatter<Long>> =
            LongIdEncoding.entries.associateWith { EncodedIdFormatter(it) }
    }
}

/**
 * Converts a TypeID string to [TypeIdComponents] with [TypeIdParser.decompose]; a malformed
 * TypeID fails conversion. Restrict the prefix with `@ValidTypeId` on a `String` parameter, or
 * check [TypeIdComponents.prefix] after binding.
 *
 * @since 4.0.0
 */
class StringToTypeIdComponentsConverter : Converter<String, TypeIdComponents> {
    override fun convert(source: String): TypeIdComponents = TypeIdParser.decompose(source)
}

/**
 * Converts [TypeIdComponents] back to its TypeID string with [TypeIdParser.encode].
 *
 * @since 4.0.0
 */
class TypeIdComponentsToStringConverter : Converter<TypeIdComponents, String> {
    override fun convert(source: TypeIdComponents): String = TypeIdParser.encode(source.prefix, source.uuid)
}
