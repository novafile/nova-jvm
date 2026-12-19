package dev.novafile.nova.seal

import dev.novafile.nova.IntValue
import dev.novafile.nova.NovaPath
import dev.novafile.nova.NovaText
import dev.novafile.nova.RecordValue
import dev.novafile.nova.StringValue
import dev.novafile.nova.Value
import dev.novafile.nova.schema.Schema
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Documents sealed by the reference implementation open here, and the reverse: age post-quantum keys, passphrases
 * and the stable-path binding. Uses `nvf` from `NVF` or the PATH, with throwaway keys and a throwaway home; skipped
 * when it cannot seal.
 */
class NvfCrossTest {
    @TempDir
    lateinit var dir: File

    private val nvf = System.getenv("NVF") ?: "nvf"
    private val schemaText = """
        @schema acme.test/ops@1.0.0
        @root Ops

        record Service:
          id: string @key
          db_url: string @secret
          pin?: u16 @secret
          replicas: u8

        record Ops:
          services: list<Service>
          owner?: string @personal
    """.trimIndent() + "\n"
    private val docText = """
        # deployment
        @schema acme.test/ops@1.0.0

        services:
          - id: api
            db_url: postgres://u:pw@db/x
            pin: 1234
            replicas: 3
          - id: web
            db_url: https://example.org/
            replicas: 2
        owner: ada@example.org
    """.trimIndent() + "\n"
    private val schema = Schema.parse(schemaText)
    private lateinit var identityFile: File
    private lateinit var identity: AgeIdentity
    private lateinit var recipient: AgeRecipient
    private val passphrase = "correct horse battery staple"

    @BeforeEach
    fun setUp() {
        assumeTrue(runCatching { run(listOf("seal", "--help")).first == 0 }.getOrDefault(false), "nvf with `seal` not found; set NVF")
        File(dir, "schemas").mkdirs()
        File(dir, "nova-catalog.nova").writeText("schemas:\n  - path: schemas/\n")
        File(dir, "schemas/ops.novs").writeText(schemaText)
        File(dir, "home/.config").mkdirs()
        val (text, r) = AgeIdentity.generate()
        identityFile = File(dir, "home/identity.txt").apply { writeText(text) }
        identity = AgeIdentity.parse(text)
        recipient = r
    }

    /** Runs nvf in [dir] with a throwaway home, never in agent mode, without a terminal. */
    private fun run(args: List<String>, env: Map<String, String> = emptyMap()): Triple<Int, String, String> {
        val pb = ProcessBuilder(listOf(nvf) + args).directory(if (::identityFile.isInitialized) dir else null)
        val e = pb.environment()
        e.keys.removeIf { it.startsWith("CLAUDE") || it.startsWith("NOVA_") || it.startsWith("XDG_") }
        if (::identityFile.isInitialized) {
            e["HOME"] = File(dir, "home").path
            e["XDG_CONFIG_HOME"] = File(dir, "home/.config").path
        }
        e["NOVA_AGENT"] = "off"
        e.putAll(env)
        pb.redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        val err = p.errorStream.bufferedReader().readText()
        check(p.waitFor(120, TimeUnit.SECONDS))
        return Triple(p.exitValue(), out, err)
    }

    private fun clearValues(v: Value) = listOf("services[id=api].db_url", "services[id=api].pin", "services[id=web].db_url").map { NovaPath.parse(it).get(v) }

    @Test
    fun nvfSealedDocumentsOpenHere() {
        val doc = File(dir, "doc.nova").apply { writeText(docText) }
        val (code, _, err) = run(
            listOf("seal", "doc.nova", "--recipient", recipient.toString(), "--passphrase", "--personal"),
            mapOf("NOVA_IDENTITY" to identityFile.path, "NOVA_PASSPHRASE" to passphrase),
        )
        assertEquals(0, code, err)
        val text = doc.readText()
        assertFalse(text.contains("postgres") || text.contains("1234") || text.contains("ada@"), text)

        val d = Document.parse(text)
        assertTrue(d.stanzas.any { it.kind == "age" && it.label == recipient.toString() })
        assertTrue(d.stanzas.any { it.kind == "argon2id" })
        for (key in listOf(d.key(listOf(identity)), d.key(listOf(PassphraseKey(passphrase))))) {
            val clear = Seal.unseal(d.value, schema, key)
            assertEquals(listOf(StringValue("postgres://u:pw@db/x"), IntValue(1234), StringValue("https://example.org/")), clearValues(clear))
            assertEquals(StringValue("ada@example.org"), (clear as RecordValue)["owner"])
        }
    }

    @Test
    fun documentsSealedHereOpenInNvf() {
        val src = Document.parse(docText)
        val (key, stanzas) = src.keyOrNew(emptyList(), listOf(recipient, PassphraseKey(passphrase)))
        val sealed = Seal.seal(src.value, schema, key, personal = false)
        val doc = File(dir, "doc.nova").apply { writeText(src.render(sealed, stanzas)) }
        val text = doc.readText()
        assertTrue(text.startsWith("# deployment\n@schema acme.test/ops@1.0.0\n@seal age "), text)
        assertFalse(text.contains("postgres") || text.contains("1234"), text)
        assertTrue(text.contains("ada@example.org"), "@personal stays clear without `personal`")

        for (env in listOf(mapOf("NOVA_IDENTITY" to identityFile.path), mapOf("NOVA_PASSPHRASE" to passphrase))) {
            val (code, out, err) = run(listOf("unseal", "doc.nova"), env)
            assertEquals(0, code, err)
            assertEquals(listOf(StringValue("postgres://u:pw@db/x"), IntValue(1234), StringValue("https://example.org/")), clearValues(NovaText.parse(out)))
        }

        // A value set here keeps the other ciphertexts and opens in nvf.
        val d = Document.parse(text)
        val k = d.key(listOf(identity))
        val path = NovaPath.parse("services[id=web].db_url")
        val next = d.set(schema, k, path, Document.inputValue(schema, path, "https://rotated.example/"))
        val api = NovaPath.parse("services[id=api].db_url")
        assertEquals(api.get(d.value), api.get(next), "an unchanged value keeps its ciphertext")
        doc.writeText(d.render(next, d.stanzas))
        val (code, out, err) = run(listOf("get", "doc.nova", "services[id=web].db_url", "--reveal", "--bare", "-r"), mapOf("NOVA_IDENTITY" to identityFile.path))
        assertEquals(0, code, err)
        assertEquals("https://rotated.example/", out.trim())
    }
}
