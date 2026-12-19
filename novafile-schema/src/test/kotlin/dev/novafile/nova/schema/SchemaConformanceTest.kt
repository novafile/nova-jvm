package dev.novafile.nova.schema

import dev.novafile.nova.NovaText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DynamicContainer
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import tools.jackson.databind.json.JsonMapper
import java.io.File

/** The `schema/` cases of the conformance suite: resolved values, and the normative set of issue paths. */
class SchemaConformanceTest {
    private val json = JsonMapper()
    private val root: File? = (System.getenv("NOVA_CONFORMANCE")?.let(::File) ?: File("../../spec/conformance")).takeIf { it.isDirectory }

    private fun expect(f: File) = json.readTree(File(f.parentFile, f.nameWithoutExtension + ".expect.json"))

    @TestFactory
    fun schemas(): List<DynamicContainer> {
        assumeTrue(root != null, "conformance suite not found; set NOVA_CONFORMANCE")
        // The proposals for sealed values (0012) and references (0013) each add one schema with its cases.
        val dirs = File(root, "schema").listFiles()!!.filter { it.isDirectory }.sortedBy { it.name } +
            listOf("sealed/schema", "references/schema").map { File(root, it) }.filter { it.isDirectory }
        return dirs.map { dir ->
            val schema by lazy { Schema.parse(File(dir, "schema.novs").readText()) }
            val tests = listOf("valid", "invalid", "partial-valid", "partial-invalid").flatMap { kind ->
                (File(dir, kind).listFiles { f -> f.name.endsWith(".nova") } ?: emptyArray()).sortedBy { it.name }.map { f ->
                    DynamicTest.dynamicTest("$kind/${f.name}") {
                        val value = NovaText.parse(f.readText())
                        val partial = kind.startsWith("partial")
                        val e = expect(f)
                        if (kind.endsWith("invalid")) {
                            val issues = try {
                                if (partial) schema.resolvePartial(value) else schema.resolve(value)
                                emptyList()
                            } catch (v: SchemaViolationException) {
                                v.issues
                            }
                            val paths = e["issue_paths"]
                            val want = (0 until paths.size()).map { paths.get(it).asString() }.toSortedSet()
                            assertEquals(want, issues.map { it.path.toString() }.toSortedSet(), issues.joinToString("\n"))
                        } else {
                            val resolved = if (partial) schema.resolvePartial(value) else schema.resolve(value)
                            assertEquals(e["canonical"].asString(), NovaText.write(resolved, dev.novafile.nova.Profile.CANONICAL))
                            assertEquals(e["revision"].asString(), resolved.revision())
                        }
                    }
                }
            }
            DynamicContainer.dynamicContainer(dir.relativeTo(root!!).path, tests)
        }
    }
}

/** The `schema-versions/` cases: change kind, minimum version and whether the release is accepted (§6.5, §6.7). */
class SchemaVersionsConformanceTest {
    private val json = JsonMapper()
    private val root: File? = (System.getenv("NOVA_CONFORMANCE")?.let(::File) ?: File("../../spec/conformance")).takeIf { it.isDirectory }

    @TestFactory
    fun versions(): List<DynamicTest> {
        assumeTrue(root != null, "conformance suite not found; set NOVA_CONFORMANCE")
        return File(root, "schema-versions").listFiles()!!.filter { it.isDirectory }.sortedBy { it.name }.map { dir ->
            DynamicTest.dynamicTest(dir.name) {
                val e = json.readTree(File(dir, "expect.json"))
                val r = Compatibility.checkVersions(Schema.parse(File(dir, "old.novs").readText()), Schema.parse(File(dir, "new.novs").readText()))
                val detail = (r.changes + r.problems).joinToString("\n")
                assertEquals(e["kind"].asString(), r.kind.name.lowercase(), detail)
                assertEquals(e["minimum"].asString(), r.minimum.toString(), detail)
                assertEquals(e["accepted"].asBoolean(), r.accepted, detail)
            }
        }
    }
}
