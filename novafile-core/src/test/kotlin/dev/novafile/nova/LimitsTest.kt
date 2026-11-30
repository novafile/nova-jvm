package dev.novafile.nova

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration

/** Hostile inputs must fail or finish quickly: the parser sits behind HTTP endpoints. */
class LimitsTest {
    private fun fast(f: () -> Unit) = assertTimeoutPreemptively(Duration.ofSeconds(5), f)

    @Test
    fun `many nested blocks parse in linear time`() = fast {
        val doc = (0 until 50_000).joinToString("") { "k$it:\n  x: 1\n" }
        assertEquals(50_000, (NovaText.parse(doc) as RecordValue).fields.size)
    }

    @Test
    fun `many tables parse in linear time`() = fast {
        val doc = (0 until 20_000).joinToString("") { "t$it[1]{a}:\n  1\n" }
        assertEquals(20_000, (NovaText.parse(doc) as RecordValue).fields.size)
    }

    @Test
    fun `huge digit strings are rejected quickly`() = fast {
        val digits = "9".repeat(2_000_000)
        for (doc in listOf("a: $digits", "a: $digits/7", "a: 1/$digits", "a: @decimal(\"$digits\")", "a: @duration(\"${digits}s\")", "a: @duration(\"PT${digits}S\")")) {
            assertThrows<NovaException> { NovaText.parse(doc) }
        }
        NovaText.parse("a: @decimal(\"1${"0".repeat(2_000_000)}\")")
        NovaText.parse("a: 1.${"0".repeat(2_000_000)}1")
    }

    @Test
    fun `long patches parse in linear time`() = fast {
        val ops = (0 until 50_000).joinToString("\n") { "= f$it: [1, 2, 3]" }
        assertEquals(50_000, NovaPatch.parse("@patch\n$ops").ops.size)
    }

    @Test
    fun `long paths parse in linear time`() = fast {
        val path = (0 until 100_000).joinToString(".") { "f$it" }
        assertEquals(100_000, NovaPath.parse(path).segments.size)
        val selectors = "a" + "[0]".repeat(100_000)
        assertEquals(100_001, NovaPath.parse(selectors).segments.size)
    }

    @Test
    fun `streams of bogus frame headers recover in linear time`() = fast {
        // Each bogus header claims a CRC'd payload reaching to the end of the input.
        val n = 20_000
        val bytes = java.io.ByteArrayOutputStream()
        repeat(n) { bytes.write(byteArrayOf(0x4E, 0x4F, 0x56, 0x41, 1, 0x04, 0xC0.toByte(), 0x84.toByte(), 0x3D)) } // 1,000,000-byte payloads
        bytes.write(ByteArray(1_100_000))
        val results = NovaBinary.readFrames(bytes.toByteArray()).toList()
        assertEquals(n, results.count { it.error != null && it.offset % 9 == 0 && it.offset < n * 9 })
    }
}
