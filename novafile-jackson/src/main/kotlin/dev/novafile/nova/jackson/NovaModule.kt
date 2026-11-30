package dev.novafile.nova.jackson

import dev.novafile.nova.DurationValue
import dev.novafile.nova.ListValue
import dev.novafile.nova.Rational
import dev.novafile.nova.RationalValue
import dev.novafile.nova.Scalars
import dev.novafile.nova.SetValue
import dev.novafile.nova.StringValue
import dev.novafile.nova.TimestampValue
import dev.novafile.nova.Value
import dev.novafile.nova.VariantValue
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JavaType
import tools.jackson.databind.SerializationConfig
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.deser.jdk.NumberDeserializers
import tools.jackson.databind.deser.std.StdDeserializer
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.ser.ValueSerializerModifier
import tools.jackson.databind.ser.std.StdSerializer
import tools.jackson.databind.type.CollectionType
import tools.jackson.databind.util.TokenBuffer
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime

/**
 * Jackson module that maps Java types onto NOVA kinds (spec §11.3). It only makes sense on a mapper
 * that writes into NOVA (see [NovaMapper]): its serializers emit NOVA values as embedded objects,
 * which JSON generators cannot write.
 *
 * Writing: `Instant`, `OffsetDateTime` and `ZonedDateTime` become timestamps (the offset is
 * presentation and is dropped), `java.time.Duration` a duration, [Rational] a rational, `Set`s a set,
 * enums a unit variant, `BigDecimal` a decimal, `byte[]` bytes, and [Value]s themselves.
 *
 * Reading: the same types accept exactly the spellings NOVA schemas resolve (§6.3), and `double`/`float`
 * targets refuse decimals, rationals and integers they cannot hold exactly (no lossy narrowing).
 */
class NovaModule : SimpleModule("nova") {
    init {
        addSerializer(Value::class.java, Embed(Value::class.java) { it })
        addSerializer(Instant::class.java, Embed(Instant::class.java) { TimestampValue(it) })
        addSerializer(OffsetDateTime::class.java, Embed(OffsetDateTime::class.java) { TimestampValue(it.toInstant()) })
        addSerializer(ZonedDateTime::class.java, Embed(ZonedDateTime::class.java) { TimestampValue(it.toInstant()) })
        addSerializer(Duration::class.java, Embed(Duration::class.java) { DurationValue(it) })
        addSerializer(Rational::class.java, Embed(Rational::class.java) { RationalValue(it) })
        setSerializerModifier(Modifier())

        addDeserializer(Value::class.java, ValueDeser())
        addDeserializer(Instant::class.java, TextDeser(Instant::class.java, Scalars::parseTimestamp))
        addDeserializer(OffsetDateTime::class.java, TextDeser(OffsetDateTime::class.java) { Scalars.parseTimestamp(it).atOffset(ZoneOffset.UTC) })
        addDeserializer(Duration::class.java, TextDeser(Duration::class.java, Scalars::parseDuration))
        addDeserializer(Rational::class.java, RationalDeser())
        for ((cls, bits) in listOf(Double::class.javaPrimitiveType!! to 53, Double::class.javaObjectType to 53, Float::class.javaPrimitiveType!! to 24, Float::class.javaObjectType to 24)) {
            @Suppress("UNCHECKED_CAST")
            addDeserializer(cls as Class<Any>, FloatGuard(cls, bits))
        }
        // Primitive-array deserializers read elements directly, bypassing the guards above.
        val doubles = FloatGuard(Double::class.javaPrimitiveType!!, 53)
        val floats = FloatGuard(Float::class.javaPrimitiveType!!, 24)
        addDeserializer(DoubleArray::class.java, ArrayDeser(DoubleArray::class.java) { p, c -> elements(p, c) { doubles.deserialize(p, c) as Double }.toDoubleArray() })
        addDeserializer(FloatArray::class.java, ArrayDeser(FloatArray::class.java) { p, c -> elements(p, c) { floats.deserialize(p, c) as Float }.toFloatArray() })
    }

    private companion object {
        /** The elements of the array at the parser, each read by [read]. */
        fun <T> elements(p: JsonParser, ctxt: DeserializationContext, read: () -> T): List<T> {
            if (p.currentToken() != JsonToken.START_ARRAY) ctxt.handleUnexpectedToken(List::class.java, p)
            val out = ArrayList<T>()
            while (p.nextToken() != JsonToken.END_ARRAY) out.add(read())
            return out
        }
    }

    private class ArrayDeser<T : Any>(cls: Class<T>, private val read: (JsonParser, DeserializationContext) -> T) : StdDeserializer<T>(cls) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): T = read(p, ctxt)
    }

    /** Writes the NOVA value [convert] makes of a Java object as an embedded object. */
    private class Embed<T : Any>(cls: Class<T>, private val convert: (T) -> Value) : StdSerializer<T>(cls) {
        override fun serialize(value: T, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeEmbeddedObject(convert(value))
        }
    }

    /** Serializes with [delegate] into a buffer and embeds the NOVA value [wrap] makes of the result. */
    private class Wrapping(private val delegate: ValueSerializer<Any>, private val wrap: (Value) -> Value) : ValueSerializer<Any>() {
        override fun serialize(value: Any, gen: JsonGenerator, ctxt: SerializationContext) {
            val buf = TokenBuffer.forGeneration()
            delegate.serialize(value, buf, ctxt)
            gen.writeEmbeddedObject(wrap(buf.asParser().use(ValueTokens::read)))
        }

        override fun createContextual(ctxt: SerializationContext, property: BeanProperty?): ValueSerializer<*> {
            @Suppress("UNCHECKED_CAST")
            val d = delegate.createContextual(ctxt, property) as ValueSerializer<Any>
            return if (d === delegate) this else Wrapping(d, wrap)
        }

        override fun resolve(ctxt: SerializationContext) = delegate.resolve(ctxt)
        override fun isEmpty(ctxt: SerializationContext, value: Any?) = delegate.isEmpty(ctxt, value)
    }

    /** Sets become NOVA sets, enums unit variants (when the enum's text is a valid tag). */
    private class Modifier : ValueSerializerModifier() {
        @Suppress("UNCHECKED_CAST")
        override fun modifyCollectionSerializer(
            config: SerializationConfig,
            valueType: CollectionType,
            beanDesc: BeanDescription.Supplier,
            serializer: ValueSerializer<*>,
        ): ValueSerializer<*> = if (Set::class.java.isAssignableFrom(valueType.rawClass)) {
            Wrapping(serializer as ValueSerializer<Any>) { SetValue((it as ListValue).items) }
        } else {
            serializer
        }

        @Suppress("UNCHECKED_CAST")
        override fun modifyEnumSerializer(
            config: SerializationConfig,
            valueType: JavaType,
            beanDesc: BeanDescription.Supplier,
            serializer: ValueSerializer<*>,
        ): ValueSerializer<*> = Wrapping(serializer as ValueSerializer<Any>) {
            if (it is StringValue && VariantValue.isValidTag(it.value)) VariantValue(it.value) else it
        }
    }

    /** Any value, from any token stream; NOVA-only kinds arrive in their JSON spelling (§11.1). */
    private class ValueDeser : StdDeserializer<Value>(Value::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Value = try {
            ValueTokens.read(p)
        } catch (e: IllegalArgumentException) {
            ctxt.reportInputMismatch(this, e.message ?: "invalid NOVA value")
        }
    }

    /** A type read from its NOVA text spelling only. */
    private class TextDeser<T : Any>(private val cls: Class<T>, private val parse: (String) -> T) : StdDeserializer<T>(cls) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): T {
            if (p.currentToken() != JsonToken.VALUE_STRING) {
                @Suppress("UNCHECKED_CAST")
                return ctxt.handleUnexpectedToken(cls, p) as T
            }
            return try {
                parse(p.getString())
            } catch (e: IllegalArgumentException) {
                ctxt.reportInputMismatch(this, e.message ?: "invalid ${cls.simpleName}")
            }
        }
    }

    /** A rational from `n/d` text, an integer (`n/1`) or a decimal (exactly), as §6.3 resolves it. */
    private class RationalDeser : StdDeserializer<Rational>(Rational::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Rational = try {
            when (p.currentToken()) {
                JsonToken.VALUE_STRING -> Rational.parse(p.getString())
                JsonToken.VALUE_NUMBER_INT -> Rational(p.getBigIntegerValue(), BigInteger.ONE)
                JsonToken.VALUE_NUMBER_FLOAT -> when (val n = p.getNumberValue()) {
                    is BigDecimal -> if (n.scale() <= 0) Rational(n.toBigIntegerExact(), BigInteger.ONE) else Rational(n.unscaledValue(), BigInteger.TEN.pow(n.scale()))
                    else -> ctxt.reportInputMismatch(this, "a float is not converted to a rational")
                }
                else -> ctxt.handleUnexpectedToken(Rational::class.java, p) as Rational
            }
        } catch (e: IllegalArgumentException) {
            ctxt.reportInputMismatch(this, e.message ?: "invalid rational")
        }
    }

    /**
     * The standard `double`/`float` deserializer, minus lossy conversions: decimals, strings, and
     * integers beyond 2^[bits] are refused instead of rounded (§11.3).
     */
    private class FloatGuard(private val cls: Class<*>, private val bits: Int) : StdDeserializer<Any>(cls) {
        @Suppress("UNCHECKED_CAST")
        private val delegate = NumberDeserializers.find(cls) as ValueDeserializer<Any>

        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Any? {
            when (p.currentToken()) {
                JsonToken.VALUE_NUMBER_FLOAT -> if (p.getNumberValue() is BigDecimal) {
                    return ctxt.reportInputMismatch(this, "a decimal is not converted to ${cls.simpleName}; use BigDecimal")
                }
                JsonToken.VALUE_NUMBER_INT -> if (p.getBigIntegerValue().abs() > BigInteger.ONE.shiftLeft(bits)) {
                    return ctxt.reportInputMismatch(this, "integer ${p.getBigIntegerValue()} is not exactly representable as ${cls.simpleName}")
                }
                JsonToken.VALUE_STRING -> return ctxt.reportInputMismatch(this, "a string is not converted to ${cls.simpleName}")
                else -> {}
            }
            return delegate.deserialize(p, ctxt)
        }

        override fun getNullValue(ctxt: DeserializationContext): Any? = delegate.getNullValue(ctxt)
    }
}
