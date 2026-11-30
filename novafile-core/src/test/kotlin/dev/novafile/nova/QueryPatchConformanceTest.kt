package dev.novafile.nova

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.json.JsonMapper
import java.io.File

/** The `query/` and `patch/` cases (§7): selected values or path errors; patched values or the failing operation. */
class QueryPatchConformanceTest {
    private val json = JsonMapper()
    private val root: File? = (System.getenv("NOVA_CONFORMANCE")?.let(::File) ?: File("../../spec/conformance")).takeIf { it.isDirectory }

    @TestFactory
    fun queries(): List<DynamicTest> {
        assumeTrue(root != null, "conformance suite not found; set NOVA_CONFORMANCE")
        return File(root, "query").listFiles()!!.filter { it.isDirectory }.flatMap { dir ->
            val doc = NovaText.parse(File(dir, "doc.nova").readText())
            val expect = json.readTree(File(dir, "expect.json"))
            (0 until expect.size()).map { i ->
                val e = expect.get(i)
                val q = e["query"].asString()
                DynamicTest.dynamicTest("${dir.name}: $q") {
                    if (e.has("error")) {
                        val kind = try {
                            NovaQuery.get(doc, q)
                            "none"
                        } catch (x: PathException) {
                            when (x.kind) {
                                PathException.Kind.NOT_FOUND -> "not-found"
                                PathException.Kind.AMBIGUOUS -> "ambiguous"
                                PathException.Kind.TYPE -> "type"
                                PathException.Kind.NOT_SINGULAR -> "not-singular"
                            }
                        } catch (x: IllegalArgumentException) {
                            "invalid-path"
                        }
                        assertEquals(e["error"].asString(), kind)
                    } else {
                        assertEquals(e["revision"].asString(), NovaQuery.get(doc, q).value.revision())
                    }
                }
            }
        }
    }

    @TestFactory
    fun patches(): List<DynamicTest> {
        assumeTrue(root != null, "conformance suite not found; set NOVA_CONFORMANCE")
        return File(root, "patch").listFiles()!!.filter { it.isDirectory }.sortedBy { it.name }.map { dir ->
            DynamicTest.dynamicTest(dir.name) {
                val doc = NovaText.parse(File(dir, "doc.nova").readText())
                val e = json.readTree(File(dir, "expect.json"))
                val patch = File(dir, "op.patch").readText()
                if (e.has("error")) {
                    val x = assertThrows<PatchException> { NovaPatch.apply(doc, patch) }
                    assertEquals(e["error"].asString(), x.kind.name.lowercase().replace('_', '-'), x.message)
                    if (e.has("op")) assertEquals(e["op"].asInt(), x.op, x.message)
                } else {
                    assertEquals(e["revision"].asString(), NovaPatch.apply(doc, patch).value.revision())
                }
            }
        }
    }

    @Test
    fun `patches touch only their target, and failures leave the document unchanged`() {
        val doc = NovaText.parse("a: true\nb: true\nc: [true, true]")
        val before = doc.revision()
        val r = NovaPatch.apply(doc, "@patch\nb: true -> false\nc[1]: true -> false")
        assertEquals(NovaText.parse("a: true\nb: false\nc: [true, false]"), r.value)
        val x = assertThrows<PatchException> { NovaPatch.apply(doc, "@patch ${doc.revision()}\n= a: 1\n? b: false") }
        assertEquals(2, x.op)
        assertEquals(before, doc.revision(), "a failed patch leaves the document unchanged")
    }

    @Test
    fun `query responses carry revision and scope`() {
        val doc = NovaText.parse("services:\n  - id: auth\n    replicas: 3\n  - id: api\n    replicas: 5")
        val text = NovaQuery.get(doc, "@get services[*].{id,replicas}").toText()
        assertEquals("@revision ${doc.revision()}\n[2]{id,replicas}:\n  auth,3\n  api,5\n", text)
        assertEquals("@revision ${doc.revision()}\n@scope services[id=api]\n5\n", NovaQuery.get(doc, "services[id=api].replicas").copy(scope = NovaPath.parse("services[id=api]")).toText())
    }
}
