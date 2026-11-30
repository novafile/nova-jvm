package dev.novafile.nova.schema

import dev.novafile.nova.NovaLines
import dev.novafile.nova.NovaStreams
import dev.novafile.nova.NovaText
import dev.novafile.nova.Profile
import dev.novafile.nova.StreamRead
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.File

/**
 * The `lines/` and `streams/` cases (proposal 0002), read in recovering mode: the records read, the `at` of each
 * skipped line or frame, and each segment's count and status. Lives here because positional cases need schemas.
 */
class StreamConformanceTest {
    private val json = JsonMapper()
    private val root: File? = (System.getenv("NOVA_CONFORMANCE")?.let(::File) ?: File("../../spec/conformance")).takeIf { it.isDirectory }

    private fun check(f: File, read: (File, Schema?) -> StreamRead) = DynamicTest.dynamicTest(f.name) {
        val e = json.readTree(File(f.parentFile, f.nameWithoutExtension + ".expect.json"))
        val novs = File(f.parentFile, f.nameWithoutExtension + ".novs")
        val r = read(f, if (novs.exists()) Schema.parse(novs.readText()) else null)
        val detail = "skipped=${r.skipped}\nsegments=${r.segments}"
        assertEquals(e["revision"].asString(), r.value.revision(), "records: ${NovaText.write(r.value, Profile.CANONICAL)}\n$detail")
        assertEquals(list(e["skipped"]).map { it["at"].asInt() }, r.skipped.map { it.at }, detail)
        assertEquals(list(e["segments"]).map { it["count"].asInt() to it["status"].asString() }, r.segments.map { it.count to it.status.name.lowercase() }, detail)
    }

    private fun list(n: JsonNode) = (0 until n.size()).map { n.get(it) }

    @TestFactory
    fun lines(): List<DynamicTest> {
        assumeTrue(root != null, "conformance suite not found; set NOVA_CONFORMANCE")
        return File(root, "lines").listFiles { f -> f.name.endsWith(".novl") }!!.sortedBy { it.name }.map { f ->
            check(f) { file, schema -> NovaLines.read(file.readText(), schema?.positional()) }
        }
    }

    @TestFactory
    fun streams(): List<DynamicTest> {
        assumeTrue(root != null, "conformance suite not found; set NOVA_CONFORMANCE")
        return File(root, "streams").listFiles { f -> f.name.endsWith(".bin") }!!.sortedBy { it.name }.map { f ->
            check(f) { file, schema -> NovaStreams.read(file.readBytes(), schema?.positional()) }
        }
    }
}
