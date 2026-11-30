package dev.novafile.nova.jackson

import dev.novafile.nova.NovaBinary
import dev.novafile.nova.NovaText
import dev.novafile.nova.Profile
import dev.novafile.nova.Value
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JavaType
import tools.jackson.databind.cfg.CoercionAction
import tools.jackson.databind.cfg.CoercionInputShape
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.type.LogicalType
import tools.jackson.databind.util.TokenBuffer
import java.lang.reflect.Type

/**
 * Reads and writes Java and Kotlin objects as NOVA text and binary frames with Jackson data binding.
 *
 * Objects are bound through Jackson's token model, so annotations, naming strategies and modules of
 * the [base] mapper apply. The mapper used for NOVA is a copy of [base] with [NovaModule] added, float
 * to integer coercion disabled, and string to integer or boolean coercion refused (§6.3).
 * Malformed NOVA throws [dev.novafile.nova.NovaException]; binding errors throw Jackson's exceptions,
 * which carry the path of the offending value.
 */
class NovaMapper @JvmOverloads constructor(base: JsonMapper = JsonMapper()) {
    /** The derived mapper. It writes embedded NOVA values, so do not use it to write JSON. */
    val objectMapper: JsonMapper = base.rebuild()
        .addModule(NovaModule())
        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        .withCoercionConfig(LogicalType.Integer) { it.setCoercion(CoercionInputShape.String, CoercionAction.Fail) }
        .withCoercionConfig(LogicalType.Boolean) { it.setCoercion(CoercionInputShape.String, CoercionAction.Fail) }
        .build()

    // ------------------------------------------------------------------
    // Objects and values
    // ------------------------------------------------------------------

    /** The NOVA value of [obj], serialized as [type] (its runtime class if null). */
    @JvmOverloads
    fun toValue(obj: Any?, type: JavaType? = null): Value {
        val buf = TokenBuffer.forGeneration()
        val writer = if (type != null) objectMapper.writerFor(type) else objectMapper.writer()
        writer.writeValue(buf, obj)
        return buf.asParser().use(ValueTokens::read)
    }

    /** Bind [value] to [type]. */
    fun <T> fromValue(value: Value, type: JavaType): T {
        // A Value target gets the value itself, losslessly; `Object` targets still get Maps and Lists.
        if (Value::class.java.isAssignableFrom(type.rawClass) && type.rawClass.isInstance(value)) {
            @Suppress("UNCHECKED_CAST")
            return value as T
        }
        val buf = TokenBuffer.forGeneration()
        ValueTokens.write(buf, value)
        return buf.asParser().use { objectMapper.readValue(it, type) }
    }

    fun <T> fromValue(value: Value, type: Class<T>): T = fromValue(value, objectMapper.constructType(type))
    fun <T> fromValue(value: Value, type: TypeReference<T>): T = fromValue(value, objectMapper.constructType(type))

    /** The Jackson type of a reflection type, for the overloads that take a [JavaType]. */
    fun constructType(type: Type): JavaType = objectMapper.constructType(type)

    // ------------------------------------------------------------------
    // Text
    // ------------------------------------------------------------------

    /** [obj] as a NOVA text document. */
    @JvmOverloads
    fun writeValueAsString(obj: Any?, profile: Profile = Profile.HUMAN, type: JavaType? = null): String =
        NovaText.write(toValue(obj, type), profile)

    fun <T> readValue(text: String, type: JavaType): T = fromValue(NovaText.parse(text), type)
    fun <T> readValue(text: String, type: Class<T>): T = fromValue(NovaText.parse(text), type)
    fun <T> readValue(text: String, type: TypeReference<T>): T = fromValue(NovaText.parse(text), type)

    // ------------------------------------------------------------------
    // Binary frames
    // ------------------------------------------------------------------

    /** [obj] as a binary frame (§5.4), compact or canonical, with an optional schema reference. */
    @JvmOverloads
    fun writeValueAsFrame(obj: Any?, schema: String? = null, canonical: Boolean = false, type: JavaType? = null): ByteArray =
        NovaBinary.writeFrame(toValue(obj, type), schema, canonical)

    fun <T> readFrame(bytes: ByteArray, type: JavaType): T = fromValue(NovaBinary.readFrame(bytes).value, type)
    fun <T> readFrame(bytes: ByteArray, type: Class<T>): T = fromValue(NovaBinary.readFrame(bytes).value, type)
    fun <T> readFrame(bytes: ByteArray, type: TypeReference<T>): T = fromValue(NovaBinary.readFrame(bytes).value, type)
}

/** Kotlin: read NOVA text as [T], keeping generic type arguments. */
inline fun <reified T> NovaMapper.readValue(text: String): T = readValue(text, object : TypeReference<T>() {})

/** Kotlin: read a binary frame as [T], keeping generic type arguments. */
inline fun <reified T> NovaMapper.readFrame(bytes: ByteArray): T = readFrame(bytes, object : TypeReference<T>() {})

/** Kotlin: bind a NOVA value to [T], keeping generic type arguments. */
inline fun <reified T> NovaMapper.fromValue(value: Value): T = fromValue(value, object : TypeReference<T>() {})
