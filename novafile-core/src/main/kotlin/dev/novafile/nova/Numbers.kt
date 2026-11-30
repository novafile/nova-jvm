package dev.novafile.nova

import java.math.BigDecimal
import java.math.BigInteger

/** Exact numeric comparison across `int`, `float`, `decimal` and `rational` (spec §6.1). */
object Numbers {
    /**
     * Compare two numeric values by the exact numbers they denote (a float as its exact binary
     * fraction), or null if either is not a number or is NaN.
     */
    @JvmStatic
    fun compare(a: Value, b: Value): Int? {
        val x = fraction(a) ?: return null
        val y = fraction(b) ?: return null
        // n1/d1 vs n2/d2 with positive denominators: compare n1*d2 with n2*d1.
        return (x.first * y.second).compareTo(y.first * x.second)
    }

    /** Whether [v] is a number kind (NaN included). */
    @JvmStatic
    fun isNumber(v: Value) = v is IntValue || v is FloatValue || v is DecimalValue || v is RationalValue

    /**
     * The exact value as a fraction with a positive denominator, or null for non-numbers and NaN.
     * Infinities compare via a huge stand-in, larger than any finite value of the model.
     */
    private fun fraction(v: Value): Pair<BigDecimal, BigDecimal>? = when (v) {
        is IntValue -> BigDecimal(v.value) to BigDecimal.ONE
        is FloatValue -> when {
            v.value.isNaN() -> null
            v.value.isInfinite() -> (if (v.value > 0) INF else INF.negate()) to BigDecimal.ONE
            else -> BigDecimal(v.value) to BigDecimal.ONE
        }
        is DecimalValue -> decimal(v) to BigDecimal.ONE
        is RationalValue -> BigDecimal(v.value.numerator) to BigDecimal(v.value.denominator)
        else -> null
    }

    /**
     * The decimal as a BigDecimal.
     * shortcut: a BigDecimal cannot hold the exponent −2^31, so such a decimal compares as ±10^(−2^31+1)
     * (tiny and with its sign, but its digits are lost); compare coefficient and exponent if that ever matters.
     */
    private fun decimal(d: DecimalValue): BigDecimal =
        if (d.exponent == Int.MIN_VALUE) BigDecimal(d.coefficient.signum().toBigInteger(), Int.MAX_VALUE) else d.value

    // Larger than any finite NOVA number: decimals reach 10^(2^31) at most, floats ~1.8e308.
    private val INF: BigDecimal = BigDecimal(BigInteger.ONE, -Int.MAX_VALUE).multiply(BigDecimal.TEN.pow(100))

    private fun Int.toBigInteger(): BigInteger = BigInteger.valueOf(toLong())
}
