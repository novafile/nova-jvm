package dev.novafile.nova

import java.math.BigDecimal
import java.math.BigInteger
import java.time.Duration
import java.time.Instant

/**
 * A NOVA value (spec §2). The model is a tree without references or cycles.
 *
 * Equality follows §2.12: values are equal exactly when their canonical binary encodings are,
 * so record, set and map equality ignore order, NaN equals NaN and `0.0` differs from `-0.0`.
 */
sealed interface Value {
    /** The canonical binary encoding (§5.2). */
    fun canonicalBytes(): ByteArray = NovaBinary.canonical(this)

    /** The revision (§2.13): `sha256:` and the hex SHA-256 of the canonical encoding. */
    fun revision(): String = NovaBinary.revision(this)

    /** The ciphertext if this is a sealed value, `@sealed("…")` (proposal 0012); the array is not copied. */
    fun asSealed(): ByteArray? = ((this as? VariantValue)?.takeIf { it.tag == VariantValue.SEALED_TAG }?.payload as? BytesValue)?.value

    /** The reference if this is `@file("…")` or `@env("…")` (proposal 0013). */
    fun asReference(): Reference? = Reference.of(this)

    /** Whether this value or a value inside it is sealed. */
    fun containsSealed(): Boolean = any(this) { it.asSealed() != null }

    /** Whether this value or a value inside it is an `@file` or `@env` reference. */
    fun containsReferences(): Boolean = any(this) { it.asReference() != null }
}

/** `null`. */
data object NullValue : Value

/** `true` or `false`. */
data class BoolValue(val value: Boolean) : Value {
    companion object {
        @JvmField val TRUE = BoolValue(true)
        @JvmField val FALSE = BoolValue(false)
    }
}

/** An integer; the supported range is that of a signed 128-bit integer, as in the reference implementation. */
class IntValue(value: BigInteger) : Value {
    val value: BigInteger = checkInt(value)

    constructor(value: Long) : this(BigInteger.valueOf(value))

    override fun equals(other: Any?) = other is IntValue && other.value == value
    override fun hashCode() = value.hashCode()
    override fun toString() = "IntValue($value)"
}

/** An IEEE 754 binary64 float, including the infinities and NaN. */
data class FloatValue(val value: Double) : Value

/**
 * An exact decimal `coefficient × 10^exponent` (§2.3), normalized: no trailing zeros in the coefficient,
 * zero is `0 × 10^0`. The coefficient fits a signed 128-bit integer and the exponent a 32-bit one.
 */
class DecimalValue(coefficient: BigInteger, exponent: Int) : Value {
    val coefficient: BigInteger
    val exponent: Int

    init {
        var c = checkDecimalCoefficient(coefficient)
        var e = exponent.toLong()
        if (c.signum() == 0) {
            e = 0
        } else {
            while (c.mod(BigInteger.TEN).signum() == 0) {
                c /= BigInteger.TEN
                e++
            }
        }
        require(e <= Int.MAX_VALUE) { "decimal exponent out of range" }
        this.coefficient = c
        this.exponent = e.toInt()
    }

    /** From a `BigDecimal`; its scale is not part of the value, so `1.50` and `1.5` are equal. */
    constructor(value: BigDecimal) : this(value.stripTrailingZeros().unscaledValue(), negateScale(value.stripTrailingZeros()))

    /**
     * The value as a `BigDecimal`. Throws [ArithmeticException] for the exponent −2^31, whose scale
     * 2^31 a `BigDecimal` cannot hold.
     */
    val value: BigDecimal
        get() {
            if (exponent == Int.MIN_VALUE) throw ArithmeticException("decimal exponent -2147483648 does not fit a BigDecimal scale")
            return BigDecimal(coefficient, -exponent)
        }

    override fun equals(other: Any?) = other is DecimalValue && other.coefficient == coefficient && other.exponent == exponent
    override fun hashCode() = 31 * coefficient.hashCode() + exponent
    override fun toString() = "DecimalValue(${Scalars.decimalText(this)})"
}

/** An exact fraction in lowest terms (§2.4). */
data class RationalValue(val value: Rational) : Value

/** A string of Unicode scalar values; unpaired surrogates are rejected. */
class StringValue(val value: String) : Value {
    init {
        checkScalarValues(value)
    }

    override fun equals(other: Any?) = other is StringValue && other.value == value
    override fun hashCode() = value.hashCode()
    override fun toString() = "StringValue(${Scalars.quote(value)})"
}

/** An octet sequence. The array is not copied; do not mutate it after construction. */
class BytesValue(val value: ByteArray) : Value {
    override fun equals(other: Any?) = other is BytesValue && other.value.contentEquals(value)
    override fun hashCode() = value.contentHashCode()
    override fun toString() = "BytesValue(${java.util.Base64.getEncoder().encodeToString(value)})"
}

/** An instant on the UTC time line, years 0001–9999 (§2.6). */
class TimestampValue(value: Instant) : Value {
    val value: Instant = checkTimestamp(value)

    override fun equals(other: Any?) = other is TimestampValue && other.value == value
    override fun hashCode() = value.hashCode()
    override fun toString() = "TimestampValue(${Scalars.timestampText(value)})"
}

/** A signed, exact span of time; the magnitude is at most `2^63 − 1` seconds (§2.7). */
class DurationValue(value: Duration) : Value {
    val value: Duration = checkDuration(value)

    override fun equals(other: Any?) = other is DurationValue && other.value == value
    override fun hashCode() = value.hashCode()
    override fun toString() = "DurationValue(${Scalars.durationText(value)})"
}

/** An ordered sequence. */
data class ListValue(val items: List<Value>) : Value

/** A fixed-length ordered sequence, distinct from a list. */
data class TupleValue(val items: List<Value>) : Value

/** A collection of distinct values; element order is not part of the value. */
class SetValue(val items: List<Value>) : Value {
    init {
        val seen = HashSet<Key>()
        for (item in items) require(seen.add(Key(item))) { "duplicate set element ${NovaText.flow(item)}" }
    }

    override fun equals(other: Any?) = other is SetValue && other.canonicalBytes().contentEquals(canonicalBytes())
    override fun hashCode() = canonicalBytes().contentHashCode()
    override fun toString() = "SetValue($items)"
}

/** String-keyed fields; field order is kept for output but is not part of the value. */
class RecordValue(fields: Map<String, Value>) : Value {
    /** The fields in the order they were written. */
    val fields: Map<String, Value> = LinkedHashMap(fields)

    init {
        this.fields.keys.forEach(::checkScalarValues)
    }

    operator fun get(key: String): Value? = fields[key]

    override fun equals(other: Any?) = other is RecordValue && other.fields == fields
    override fun hashCode() = fields.hashCode()
    override fun toString() = "RecordValue($fields)"

    companion object {
        @JvmField val EMPTY = RecordValue(emptyMap())
    }
}

/** Entries with unique keys of any kind; entry order is not part of the value. */
class MapValue(val entries: List<Pair<Value, Value>>) : Value {
    init {
        val seen = HashSet<Key>()
        for ((k, _) in entries) require(seen.add(Key(k))) { "duplicate map key ${NovaText.flow(k)}" }
    }

    override fun equals(other: Any?) = other is MapValue && other.canonicalBytes().contentEquals(canonicalBytes())
    override fun hashCode() = canonicalBytes().contentHashCode()
    override fun toString() = "MapValue($entries)"
}

/**
 * A tag and an optional payload: `!active`, `!failed("disk full")`, `!"at start"(x)`.
 *
 * Tags starting with `@` are reserved (§2.11). Only the literals of stored data have one: a sealed value
 * `@sealed("…")` with a [BytesValue] payload (proposal 0012) and the references `@file("…")` and `@env("…")`
 * with a [StringValue] payload (proposal 0013). [sealed] and [Reference.toValue] build them.
 */
data class VariantValue(val tag: String, val payload: Value? = null) : Value {
    init {
        require(tag.isNotEmpty()) { "variant tag is empty" }
        require(!tag.startsWith("@") || isLiteral(tag, payload)) { reservedTag(tag) }
        checkScalarValues(tag)
    }

    companion object {
        /** The tag of a sealed value (proposal 0012). */
        const val SEALED_TAG = "@sealed"

        /** The tag of a file reference (proposal 0013). */
        const val FILE_TAG = "@file"

        /** The tag of an environment reference (proposal 0013). */
        const val ENV_TAG = "@env"

        /** A sealed value holding [ciphertext]. */
        @JvmStatic
        fun sealed(ciphertext: ByteArray) = VariantValue(SEALED_TAG, BytesValue(ciphertext))

        /** Whether `@`-tag [tag] with [payload] is one of the literals stored data may hold. */
        private fun isLiteral(tag: String, payload: Value?) =
            (tag == SEALED_TAG && payload is BytesValue) || ((tag == FILE_TAG || tag == ENV_TAG) && payload is StringValue)

        internal fun reservedTag(tag: String) =
            "variant tag ${Scalars.quote(tag)} starts with `@`, which is reserved for implementation markers such as @redacted"

        /** Whether [tag] is a valid variant tag: non-empty and not starting with `@` (§2.11). */
        @JvmStatic
        fun isValidTag(tag: String) = tag.isNotEmpty() && !tag.startsWith("@")
    }
}

/** Whether [v] or a value inside it satisfies [p]. */
private fun any(v: Value, p: (Value) -> Boolean): Boolean = p(v) || when (v) {
    is ListValue -> v.items.any { any(it, p) }
    is TupleValue -> v.items.any { any(it, p) }
    is SetValue -> v.items.any { any(it, p) }
    is MapValue -> v.entries.any { (k, x) -> any(k, p) || any(x, p) }
    is RecordValue -> v.fields.values.any { any(it, p) }
    is VariantValue -> v.payload?.let { any(it, p) } ?: false
    else -> false
}

/** A value compared by its canonical encoding; used for duplicate checks. */
internal class Key(value: Value) {
    private val bytes = value.canonicalBytes()

    override fun equals(other: Any?) = other is Key && other.bytes.contentEquals(bytes)
    override fun hashCode() = bytes.contentHashCode()
}

/** Exact fraction `numerator / denominator` with `denominator > 0`, in lowest terms; components fit 128 bits. */
class Rational(numerator: BigInteger, denominator: BigInteger) {
    val numerator: BigInteger
    val denominator: BigInteger

    init {
        require(denominator.signum() != 0) { "rational denominator is zero" }
        val g = numerator.gcd(denominator).let { if (it.signum() == 0) BigInteger.ONE else it }
        val sign = denominator.signum().toBigInteger()
        this.numerator = checkInt(numerator / g * sign)
        this.denominator = checkInt(denominator / g * sign)
    }

    constructor(numerator: Long, denominator: Long) : this(BigInteger.valueOf(numerator), BigInteger.valueOf(denominator))

    override fun equals(other: Any?) = other is Rational && other.numerator == numerator && other.denominator == denominator
    override fun hashCode() = 31 * numerator.hashCode() + denominator.hashCode()

    /** `n/d`, the canonical spelling. */
    override fun toString() = "$numerator/$denominator"

    companion object {
        /** Parse `n/d` (§4.5 grammar). */
        @JvmStatic
        fun parse(text: String): Rational {
            if (Scalars.numberKind(text) != Scalars.NumKind.RATIONAL) throw IllegalArgumentException("invalid rational \"${Scalars.brief(text)}\"")
            val slash = text.indexOf('/')
            return Rational(Scalars.boundedInt(text.substring(0, slash)), Scalars.boundedInt(text.substring(slash + 1)))
        }
    }
}

private val INT_MAX: BigInteger = BigInteger.ONE.shiftLeft(127) - BigInteger.ONE
private val INT_MIN: BigInteger = BigInteger.ONE.shiftLeft(127).negate()
private const val MIN_SECS = -62_135_596_800L // 0001-01-01T00:00:00Z
private const val MAX_SECS = 253_402_300_799L // 9999-12-31T23:59:59Z

internal fun checkInt(i: BigInteger): BigInteger {
    require(i in INT_MIN..INT_MAX) { "integer $i is out of range (signed 128-bit)" }
    return i
}

internal fun checkDecimalCoefficient(c: BigInteger): BigInteger {
    require(c.bitLength() <= 127) { "decimal exceeds 38 significant digits" }
    return c
}

/** The exponent of a `BigDecimal` with [d]'s scale; the scale −2^31 has no 32-bit exponent. */
private fun negateScale(d: BigDecimal): Int {
    require(d.scale() != Int.MIN_VALUE || d.signum() == 0) { "decimal exponent out of range" }
    return if (d.signum() == 0) 0 else -d.scale()
}

internal fun checkTimestamp(t: Instant): Instant {
    require(t.epochSecond in MIN_SECS..MAX_SECS) { "timestamp out of range (years 0001-9999)" }
    return t
}

internal fun checkDuration(d: Duration): Duration {
    // The magnitude must fit (2^63 - 1) seconds; Duration's minimum is one second longer.
    require(d.seconds != Long.MIN_VALUE) { "duration out of range" }
    require(!(d.seconds == Long.MAX_VALUE && d.nano > 0)) { "duration out of range" }
    return d
}

internal fun checkScalarValues(s: String) {
    var i = 0
    while (i < s.length) {
        val c = s[i]
        if (Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1])) {
            i += 2
            continue
        }
        require(!Character.isSurrogate(c)) { "string contains an unpaired surrogate" }
        i++
    }
}
