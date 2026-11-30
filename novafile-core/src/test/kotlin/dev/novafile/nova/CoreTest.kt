package dev.novafile.nova

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigInteger

class CoreTest {
    @Test
    fun `deep nesting is rejected, not a stack overflow`() {
        assertThrows<NovaException> { NovaText.parse("a: " + "[".repeat(100_000)) }
        // Nested one-element lists: tag 0x0A, count 1, repeated.
        val deep = ByteArray(100_000) { if (it % 2 == 0) 0x0A else 1 }
        assertThrows<NovaException> { NovaBinary.decode(deep) }
    }

    @Test
    fun `unpaired surrogates are rejected`() {
        assertThrows<IllegalArgumentException> { StringValue("a\uD800b") }
        assertThrows<NovaException> { NovaText.parse("a: \"\\uD800\"") }
    }

    @Test
    fun `integers beyond 128 bits are rejected`() {
        assertThrows<IllegalArgumentException> { IntValue(BigInteger.ONE.shiftLeft(127)) }
        assertThrows<NovaException> { NovaText.parse("a: 170141183460469231731687303715884105728") }
        assertEquals(IntValue(BigInteger.ONE.shiftLeft(127).negate()), NovaText.parse("a: -170141183460469231731687303715884105728").let { (it as RecordValue)["a"] })
    }

    @Test
    fun `canonical float text`() {
        assertEquals("1.0", Scalars.floatText(1.0))
        assertEquals("-0.0", Scalars.floatText(-0.0))
        assertEquals("0.0001", Scalars.floatText(0.0001))
        assertEquals("1e-5", Scalars.floatText(0.00001))
        assertEquals("1e16", Scalars.floatText(1e16))
        assertEquals("1234567890123456.0", Scalars.floatText(1234567890123456.0))
        assertEquals("1.5e300", Scalars.floatText(1.5e300))
    }

    @Test
    fun `frames reject corruption`() {
        val f = NovaBinary.writeFrame(NovaText.parse("a: 1"))
        f[f.size - 6] = (f[f.size - 6] + 1).toByte()
        assertThrows<NovaException> { NovaBinary.readFrame(f) }
    }

    @Test
    fun `range CRCs equal plain CRC-32`() {
        val buf = ByteArray(5_000).also { java.util.Random(7).nextBytes(it) }
        val ranges = Crc32Ranges(buf)
        val rnd = java.util.Random(11)
        repeat(2_000) {
            val a = rnd.nextInt(buf.size + 1)
            val b = a + rnd.nextInt(buf.size - a + 1)
            assertEquals(java.util.zip.CRC32().apply { update(buf, a, b - a) }.value, ranges.range(a, b), "[$a, $b)")
        }
    }
}
