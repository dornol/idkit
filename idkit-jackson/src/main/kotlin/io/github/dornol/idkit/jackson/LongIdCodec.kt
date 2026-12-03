package io.github.dornol.idkit.jackson

import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.deser.std.StdDeserializer
import tools.jackson.databind.deser.std.StdScalarDeserializer
import tools.jackson.databind.ser.std.StdSerializer
import tools.jackson.databind.ser.std.ToStringSerializer

/** Canonical decimal: `0`, or an optional `-` followed by a non-zero digit and more digits. */
private val CANONICAL_LONG = Regex("0|-?[1-9][0-9]{0,18}")

/**
 * Reads one `Long` id from the current token: a JSON integer within the `Long` range, or a
 * string in canonical decimal form. Returns `null` only for a JSON `null` token.
 */
internal fun readLongId(p: JsonParser, ctxt: DeserializationContext, targetType: Class<*>): Long? =
    when (p.currentToken()) {
        JsonToken.VALUE_NUMBER_INT -> when (p.numberType) {
            JsonParser.NumberType.INT, JsonParser.NumberType.LONG -> p.longValue
            else -> ctxt.handleWeirdNumberValue(targetType, p.numberValue, "id is outside the Long range") as Long?
        }
        JsonToken.VALUE_STRING -> parseLongId(p.string, ctxt, targetType)
        JsonToken.VALUE_NULL -> null
        else -> ctxt.handleUnexpectedToken(targetType, p) as Long?
    }

private fun parseLongId(text: String, ctxt: DeserializationContext, targetType: Class<*>): Long? {
    if (CANONICAL_LONG.matches(text)) {
        text.toLongOrNull()?.let { return it } // null only for 19-digit overflow
    }
    return ctxt.handleWeirdStringValue(
        targetType,
        text,
        "expected a Long id as a JSON integer or a canonical decimal string",
    ) as Long?
}

/** Serializer for `Long` / `long`: writes the decimal digits as a JSON string. */
internal val LONG_AS_STRING_SERIALIZER: ToStringSerializer = ToStringSerializer.instance

/** Deserializer for `Long` (boxed) and `long` (primitive) id properties and elements. */
internal class LongIdDeserializer(private val primitive: Boolean) :
    StdScalarDeserializer<Long>(if (primitive) Long::class.javaPrimitiveType!! else Long::class.javaObjectType) {

    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Long? =
        readLongId(p, ctxt, handledType()) ?: getNullValue(ctxt)

    override fun getNullValue(ctxt: DeserializationContext): Long? {
        if (!primitive) return null
        if (ctxt.isEnabled(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)) {
            ctxt.reportInputMismatch<Any>(this, "Cannot map `null` into a primitive `long` id")
        }
        return 0L
    }

    companion object {
        val BOXED = LongIdDeserializer(primitive = false)
        val PRIMITIVE = LongIdDeserializer(primitive = true)
    }
}

/** Serializer for `long[]`: writes a JSON array of decimal strings. */
internal object LongArrayAsStringsSerializer : StdSerializer<LongArray>(LongArray::class.java) {
    private fun readResolve(): Any = LongArrayAsStringsSerializer

    override fun isEmpty(ctxt: SerializationContext, value: LongArray?): Boolean = value == null || value.isEmpty()

    override fun serialize(value: LongArray, gen: JsonGenerator, ctxt: SerializationContext) {
        gen.writeStartArray(value, value.size)
        for (element in value) gen.writeString(element.toString())
        gen.writeEndArray()
    }
}

/** Deserializer for `long[]`: accepts an array whose elements are JSON integers or decimal strings. */
internal object LongArrayIdDeserializer : StdDeserializer<LongArray>(LongArray::class.java) {
    private fun readResolve(): Any = LongArrayIdDeserializer

    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): LongArray {
        if (!p.isExpectedStartArrayToken) {
            return ctxt.handleUnexpectedToken(LongArray::class.java, p) as LongArray
        }
        var values = LongArray(8)
        var size = 0
        while (p.nextToken() != JsonToken.END_ARRAY) {
            val element = readLongId(p, ctxt, java.lang.Long.TYPE)
                ?: ctxt.reportInputMismatch(this, "`null` is not a valid element of a `long[]` id array")
            if (size == values.size) values = values.copyOf(size * 2)
            values[size++] = element
        }
        return values.copyOf(size)
    }
}
