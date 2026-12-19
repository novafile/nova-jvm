package dev.novafile.nova.seal

import dev.novafile.nova.NovaBinary
import dev.novafile.nova.NovaText
import dev.novafile.nova.Profile
import dev.novafile.nova.RecordValue
import dev.novafile.nova.Reference
import dev.novafile.nova.StringValue
import dev.novafile.nova.Value
import dev.novafile.nova.schema.Schema
import dev.novafile.nova.schema.SchemaViolationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.File
import java.io.IOException
import java.util.HexFormat

/** The `sealed/unseal/` (proposal 0012) and `references/resolve/` (proposal 0013) cases of the conformance suite. */
class SealConformanceTest {
    private val json = JsonMapper()
    private val root: File? = (System.getenv("NOVA_CONFORMANCE")?.let(::File) ?: File("../../spec/conformance")).takeIf { it.isDirectory }

    private fun cases(dir: String): List<File> {
        assumeTrue(root != null, "conformance suite not found; set NOVA_CONFORMANCE")
        return File(root, dir).listFiles { f -> f.isDirectory }!!.sortedBy { it.name }
    }

    private fun check(d: File, got: () -> Value, error: (Exception) -> Pair<String, String>?) {
        val e = json.readTree(File(d, "expect.json"))
        val result = try {
            Result.success(got())
        } catch (x: Exception) {
            Result.failure(x)
        }
        if (e.has("error")) {
            val x = result.exceptionOrNull() ?: throw AssertionError("expected ${e["error"]}, got a value")
            val (kind, message) = error(x as Exception) ?: throw x
            assertEquals(e["error"].asString(), kind, message)
            // The messages of schema issues are informative; the others are the implementations' shared text.
            if (kind != "invalid") assertEquals(e["message"].asString(), message)
        } else {
            val v = result.getOrThrow()
            assertValue(e, v)
        }
    }

    private fun assertValue(e: JsonNode, v: Value) {
        assertEquals(e["canonical"].asString(), NovaText.write(v, Profile.CANONICAL))
        assertEquals(e["binary"].asString(), HexFormat.of().formatHex(NovaBinary.canonical(v)))
        assertEquals(e["revision"].asString(), v.revision())
    }

    @TestFactory
    fun unseal(): List<DynamicTest> = cases("sealed/unseal").map { d ->
        DynamicTest.dynamicTest(d.name) {
            val schema = Schema.parse(File(d, "schema.novs").readText())
            val doc = NovaText.parse(File(d, "doc.nova").readText())
            val key = DataKey.of(HexFormat.of().parseHex(File(d, "key.hex").readText().trim()))
            // Write-only values (suite 3) open with the age identity in `identity.txt`.
            val identities = File(d, "identity.txt").takeIf { it.exists() }?.let { listOf(AgeIdentity.parse(it.readText().trim())) } ?: emptyList()
            check(d, { Seal.unsealWith(doc, schema, key, identities) }) { x ->
                when (x) {
                    is SealException.Decrypt -> "decrypt" to x.message!!
                    is SealException.OtherKey -> "other-key" to x.message!!
                    is SealException.WriteOnly -> "write-only" to x.message!!
                    is SealException.Invalid -> "invalid" to x.message!!
                    is SealException.Unplaced -> "unplaced" to x.message!!
                    is SealException.Clear -> "clear" to x.message!!
                    is SealException -> "format" to x.message!!
                    else -> null
                }
            }
        }
    }

    @TestFactory
    fun resolve(): List<DynamicTest> = cases("references/resolve").map { d ->
        DynamicTest.dynamicTest(d.name) {
            val schema = Schema.parse(File(d, "schema.novs").readText())
            val doc = NovaText.parse(File(d, "doc.nova").readText())
            val fetched = NovaText.parse(File(d, "fetched.nova").readText()) as RecordValue
            val fetch = { r: Reference ->
                val k = when (r) {
                    is Reference.Env -> "env:${r.name}"
                    is Reference.File -> "file:${r.path}"
                }
                (fetched[k] as? StringValue)?.value ?: throw IOException("is not in the fetched values")
            }
            check(d, { schema.resolve(References.resolve(doc, schema, fetch)) }) { x ->
                when (x) {
                    is SealException.Invalid -> "invalid" to x.message!!
                    is SchemaViolationException -> "invalid" to x.message!!
                    is SealException -> "reference" to x.message!!
                    else -> null
                }
            }
        }
    }
}
