package dev.novafile.nova.jackson

import dev.novafile.nova.BoolValue
import dev.novafile.nova.BytesValue
import dev.novafile.nova.DecimalValue
import dev.novafile.nova.DurationValue
import dev.novafile.nova.FloatValue
import dev.novafile.nova.IntValue
import dev.novafile.nova.ListValue
import dev.novafile.nova.MapValue
import dev.novafile.nova.NullValue
import dev.novafile.nova.RationalValue
import dev.novafile.nova.RecordValue
import dev.novafile.nova.Scalars
import dev.novafile.nova.SetValue
import dev.novafile.nova.StringValue
import dev.novafile.nova.TimestampValue
import dev.novafile.nova.TupleValue
import dev.novafile.nova.Value
import dev.novafile.nova.VariantValue
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import java.math.BigDecimal

/**
 * Bridges NOVA values and Jackson token streams.
 *
 * Writing a value maps NOVA's extra kinds onto Jackson's model the way language bindings see them
 * (spec §11.1, §11.3): timestamps, durations and rationals become their canonical text, so that
 * target types parse them; decimals stay exact `BigDecimal` numbers; unit variants become their tag
 * and variants with a payload `{tag: payload}`; tuples and sets become arrays; maps with scalar keys
 * become objects keyed by the key text, other maps arrays of `[key, value]` pairs.
 */
internal object ValueTokens {
    fun write(g: JsonGenerator, v: Value) {
        when (v) {
            NullValue -> g.writeNull()
            is BoolValue -> g.writeBoolean(v.value)
            is IntValue -> when {
                // The narrowest type, as a JSON parser reports it, so untyped targets get Integer, Long or BigInteger.
                v.value.bitLength() < 32 -> g.writeNumber(v.value.toInt())
                v.value.bitLength() < 64 -> g.writeNumber(v.value.toLong())
                else -> g.writeNumber(v.value)
            }
            is FloatValue -> g.writeNumber(v.value)
            // The exponent -2^31 has no BigDecimal scale; such a decimal travels as its canonical text.
            is DecimalValue -> if (v.exponent == Int.MIN_VALUE) g.writeString(Scalars.decimalText(v)) else g.writeNumber(v.value)
            is RationalValue -> g.writeString(v.value.toString())
            is StringValue -> g.writeString(v.value)
            is BytesValue -> g.writeBinary(v.value)
            is TimestampValue -> g.writeString(Scalars.timestampText(v.value))
            is DurationValue -> g.writeString(Scalars.durationText(v.value))
            is ListValue -> array(g, v.items)
            is TupleValue -> array(g, v.items)
            is SetValue -> array(g, v.items)
            is RecordValue -> {
                g.writeStartObject()
                for ((k, x) in v.fields) {
                    g.writeName(k)
                    write(g, x)
                }
                g.writeEndObject()
            }
            is MapValue -> {
                val keys = v.entries.map { (k, _) -> keyText(k) }
                if (keys.all { it != null } && keys.toSet().size == keys.size) {
                    g.writeStartObject()
                    v.entries.forEachIndexed { i, (_, x) ->
                        g.writeName(keys[i])
                        write(g, x)
                    }
                    g.writeEndObject()
                } else {
                    g.writeStartArray()
                    for ((k, x) in v.entries) array(g, listOf(k, x))
                    g.writeEndArray()
                }
            }
            is VariantValue -> {
                val p = v.payload
                if (p == null) {
                    g.writeString(v.tag)
                } else {
                    g.writeStartObject()
                    g.writeName(v.tag)
                    write(g, p)
                    g.writeEndObject()
                }
            }
        }
    }

    private fun array(g: JsonGenerator, items: List<Value>) {
        g.writeStartArray()
        items.forEach { write(g, it) }
        g.writeEndArray()
    }

    /** The object key a map key becomes, or null if it is not a scalar with an unambiguous text. */
    private fun keyText(k: Value): String? = when (k) {
        is StringValue -> k.value
        is IntValue -> k.value.toString()
        is BoolValue -> k.value.toString()
        else -> null
    }

    /**
     * Read the value at the parser's current token (advancing first if there is none), leaving the
     * parser on its last token. Embedded [Value]s (written by [NovaModule]'s serializers) are taken as
     * they are, embedded byte arrays become bytes.
     */
    fun read(p: JsonParser): Value {
        val t = p.currentToken() ?: p.nextToken() ?: throw IllegalArgumentException("no value")
        return when (t) {
            JsonToken.START_OBJECT -> {
                val fields = LinkedHashMap<String, Value>()
                while (p.nextToken() == JsonToken.PROPERTY_NAME) {
                    val name = p.currentName()
                    p.nextToken()
                    require(fields.put(name, read(p)) == null) { "duplicate key \"$name\"" }
                }
                RecordValue(fields)
            }
            JsonToken.START_ARRAY -> {
                val items = ArrayList<Value>()
                while (p.nextToken() != JsonToken.END_ARRAY) items.add(read(p))
                ListValue(items)
            }
            JsonToken.VALUE_STRING -> StringValue(p.getString())
            JsonToken.VALUE_NUMBER_INT -> IntValue(p.getBigIntegerValue())
            JsonToken.VALUE_NUMBER_FLOAT -> when (val n = p.getNumberValue()) {
                is BigDecimal -> DecimalValue(n)
                else -> FloatValue(n.toDouble())
            }
            JsonToken.VALUE_TRUE -> BoolValue.TRUE
            JsonToken.VALUE_FALSE -> BoolValue.FALSE
            JsonToken.VALUE_NULL -> NullValue
            JsonToken.VALUE_EMBEDDED_OBJECT -> when (val o = p.getEmbeddedObject()) {
                null -> NullValue
                is Value -> o
                is ByteArray -> BytesValue(o)
                else -> throw IllegalArgumentException("cannot represent ${o.javaClass.name} in NOVA")
            }
            else -> throw IllegalArgumentException("unexpected token $t")
        }
    }
}
