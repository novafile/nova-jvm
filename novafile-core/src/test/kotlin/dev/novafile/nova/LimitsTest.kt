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
}
