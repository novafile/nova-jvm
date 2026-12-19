package dev.novafile.nova

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigInteger

class CoreTest {
    @Test
    fun `rewrite keeps comments and changes only the values that changed`() {
        val src = """
            # header
            @schema x@1.0.0

            # the service
            name: api   # trailing
            port: 0x1F
            tags: [a, b]
            rows[2]{k, v}:
              a, 1
              b, 2
            text: |
              block
        """.trimIndent() + "\n"
        val v = NovaText.parse(src) as RecordValue
        val rows = v["rows"] as ListValue
        val changed = RecordValue(
            LinkedHashMap(v.fields).apply {
                put("name", StringValue("web two"))
                put("tags", ListValue(listOf(StringValue("a"), StringValue("c"))))
                put("rows", ListValue(listOf(rows.items[0], RecordValue(mapOf("k" to StringValue("b"), "v" to IntValue(3))))))
            },
        )
        val out = NovaText.rewrite(src, changed)!!
        assertEquals(src.replace("name: api ", "name: \"web two\" ").replace("[a, b]", "[a, c]").replace("b, 2", "b, 3"), out)
        assertEquals(changed, NovaText.parse(out))

        assertEquals(null, NovaText.rewrite(src, RecordValue(LinkedHashMap(v.fields).apply { put("extra", IntValue(1)) })))
        assertEquals(null, NovaText.rewrite(src, RecordValue(LinkedHashMap(v.fields).apply { put("text", StringValue("other")) })))
        assertEquals(src, NovaText.rewrite(src, v))
    }

    @Test
    fun `frames carry the seal lines`() {
        val f = NovaBinary.readFrame(NovaBinary.writeFrame(NovaText.parse("a: 1"), schema = "x@1.0.0", seal = listOf("age AQID age1x", "psk(id=d) AA")))
        assertEquals(listOf("age AQID age1x", "psk(id=d) AA"), f.seal)
        assertEquals("x@1.0.0", f.schema)
        assertEquals(emptyList<String>(), NovaBinary.readFrame(NovaBinary.writeFrame(NovaText.parse("a: 1"))).seal)
    }

    @Test
    fun `nova 0_1 documents cannot hold sealed values or references`() {
        NovaText.parse("@nova 0.1\na: 1\n")
        NovaText.parse("@nova 0.2\na: @sealed(\"AQ==\")\n")
        NovaText.parse("a: @env(\"X\")\n")
        for (doc in listOf("@nova 0.1\na: @sealed(\"AQ==\")\n", "@nova 0.1\na: @file(\"x\")\n", "@nova 0.1\n@seal age AA\na: 1\n")) {
            val e = assertThrows<NovaException>(doc) { NovaText.parse(doc) }
            assert(e.message!!.contains("needs NOVA 0.2; declare @nova 0.2")) { e.message!! }
        }
    }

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
