package dev.novafile.nova

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.json.JsonMapper
import java.io.File

/**
 * Runs the cross-implementation conformance suite (`spec/conformance`): text and binary cases.
 * The suite is found in `$NOVA_CONFORMANCE` or in a `spec/` checkout next to this repository.
 */
class ConformanceTest {
    private val json = JsonMapper()

    private val root: File? = (System.getenv("NOVA_CONFORMANCE")?.let(::File) ?: File("../../spec/conformance"))
        .takeIf { it.isDirectory }

    private fun cases(dir: String, ext: String): List<File> {
        assumeTrue(root != null, "conformance suite not found; set NOVA_CONFORMANCE")
        return File(root, dir).listFiles { f -> f.name.endsWith(ext) }!!.sortedBy { it.name }
    }

    /** Text cases of the specification and of the proposals that add literals: sealed values (0012), references (0013). */
    private fun textCases(kind: String) = listOf("text", "sealed/text", "references/text").flatMap { d -> cases("$d/$kind", ".nova").map { "$d/${it.name}" to it } }

    private fun expect(f: File) = json.readTree(File(f.parentFile, f.name.substringBeforeLast('.') + ".expect.json"))

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @TestFactory
    fun textValid() = textCases("valid").map { (name, f) ->
        DynamicTest.dynamicTest(name) {
            val e = expect(f)
            val v = NovaText.parse(f.readText())
            assertEquals(e["revision"].asString(), v.revision(), "revision")
            assertEquals(e["binary"].asString(), hex(v.canonicalBytes()), "binary")
            assertEquals(e["canonical"].asString(), NovaText.write(v, Profile.CANONICAL), "canonical")
            // Every profile must re-parse to an equal value (§4.10).
            for (p in Profile.entries) assertEquals(v.revision(), NovaText.parse(NovaText.write(v, p)).revision(), "round trip $p")
            // And so must both binary encodings and a frame.
            assertEquals(v, NovaBinary.decode(NovaBinary.encode(v)))
            assertEquals(v, NovaBinary.decode(v.canonicalBytes()))
            assertEquals(v, NovaBinary.readFrame(NovaBinary.writeFrame(v, schema = "x@1.0.0")).value)
        }
    }

    @TestFactory
    fun textInvalid() = textCases("invalid").map { (name, f) ->
        DynamicTest.dynamicTest(name) {
            val e = assertThrows<NovaException> { NovaText.parse(f.readText()) }
            // Where the case names its message, so does the error: a reserved tag, a bad reference.
            expect(f)["message"]?.asString()?.takeIf { name.startsWith("sealed/") || name.startsWith("references/") }?.let { m ->
                assert(e.message!!.contains(m.substringBefore(": Invalid symbol"))) { "${e.message} does not say $m" }
            }
        }
    }

    @TestFactory
    fun binaryValid() = cases("binary/valid", ".bin").map { f ->
        DynamicTest.dynamicTest(f.name) {
            val v = NovaBinary.decode(f.readBytes())
            assertEquals(expect(f)["revision"].asString(), v.revision())
        }
    }

    @TestFactory
    fun binaryInvalid() = cases("binary/invalid", ".bin").map { f ->
        DynamicTest.dynamicTest(f.name) { assertThrows<NovaException> { NovaBinary.decode(f.readBytes()) } }
    }
}
