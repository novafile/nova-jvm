package dev.novafile.nova.schema

import dev.novafile.nova.NovaText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File

class SchemaTest {
    private val suite = (System.getenv("NOVA_CONFORMANCE")?.let(::File) ?: File("../../spec/conformance")).takeIf { it.isDirectory }

    /** Fingerprints as the reference CLI prints them (`nvf schema fingerprint`). */
    @Test
    fun `fingerprints match the reference implementation`() {
        assumeTrue(suite != null, "conformance suite not found")
        val expected = mapOf(
            "infrastructure" to "baf8ad5c15586601",
            "unions" to "e799d897958f9199",
            "patterns" to "374c35a190fe8cff",
            "std" to "8da53155f94e2e2b",
            "record-rules" to "c8f91a32a24ad602",
            "quoted-variants" to "023fc465050f62d1",
        )
        for ((dir, fp) in expected) {
            assertEquals(fp, Schema.parse(File(suite, "schema/$dir/schema.novs").readText()).fingerprint(), dir)
        }
    }

    @Test
    fun `I-Regexp is enforced and matched linearly`() {
        for (bad in listOf("\\d+", "(?:a)", "a*?", "[a-z", "\\w", "a{2,1}")) {
            assertThrows<IllegalArgumentException>(bad) { IRegexp.compile(bad) }
        }
        val p = IRegexp.compile("(a+)+b")
        // Catastrophic for a backtracking engine; RE2 answers at once.
        assertFalse(p.matches("a".repeat(100_000) + "c"))
        assertTrue(IRegexp.compile("^a.c$").matches("^abc$"))
        assertFalse(IRegexp.compile("a.c").matches("a\nc"))
    }

    @Test
    fun `issues carry paths and resolution converts`() {
        val s = Schema.parse(
            """
            @schema t@1.0.0
            @root R
            enum Status = active | failed(string)
            record R:
              at: timestamp
              status: Status = !active
              ports: list<u16 @range(1..)>
            """.trimIndent(),
        )
        val ok = s.resolve(NovaText.parse("at: 2026-11-17T16:00:00Z\nports: [80]"))
        assertEquals(NovaText.parse("at: @timestamp(\"2026-11-17T16:00:00Z\")\nstatus: !active\nports: [80]"), ok)
        val e = assertThrows<SchemaViolationException> { s.resolve(NovaText.parse("at: soon\nports: [0, 70000]\nextra: 1")) }
        assertEquals(listOf("at", "ports[0]", "ports[1]", "extra"), e.issues.map { it.path.toString() })
    }

    @Test
    fun `positional streams round-trip and refuse a different schema`() {
        val text = "@schema events@1.0.0\n@root Event[]\nrecord Event:\n  id: u32\n  level: Level\n  msg?: string\nenum Level = info | error\n"
        val s = Schema.parse(text)
        val records = (NovaText.parse("- {id: 1, level: info, msg: started}\n- {id: 2, level: !error}") as dev.novafile.nova.ListValue).items
        val header = dev.novafile.nova.StreamHeader(schema = s.positional().reference, mode = dev.novafile.nova.StreamMode.Positional)
        val lines = dev.novafile.nova.NovaLines.write(records, header, s.positional())
        assertTrue("(1, !info, started)" in lines && "(2, !error, !_)" in lines, lines)
        val expected = s.resolve(dev.novafile.nova.ListValue(records))
        assertEquals(expected, dev.novafile.nova.NovaLines.readStrict(lines, s.positional()).value)
        assertEquals(expected, dev.novafile.nova.NovaStreams.read(dev.novafile.nova.NovaStreams.write(records, header, s.positional()), s.positional()).value)
        val other = Schema.parse(text.replace("1.0.0", "1.0.1"))
        assertTrue(dev.novafile.nova.NovaLines.read(lines, other.positional()).skipped.isNotEmpty())
    }
}
