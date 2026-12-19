package dev.novafile.nova.spring

import dev.novafile.nova.NovaText
import dev.novafile.nova.schema.Schema
import dev.novafile.nova.seal.PassphraseKey
import dev.novafile.nova.seal.Seal
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.core.io.FileSystemResource
import java.io.File
import java.time.Duration

class NovaPropertySourceLoaderTest {
    private val schema = """
        @schema acme.test/app@1.0.0
        @root App
        enum Mode:
          fast
          safe
        record Server:
          host: string
          port: u16 = 8080
        record App:
          name: string
          mode: Mode = safe
          timeout: duration = 5s
          servers: list<Server>
          token?: string @secret
          db_password?: string @secret
    """.trimIndent() + "\n"

    @ConfigurationProperties("")
    data class Server(val host: String, val port: Int)

    @ConfigurationProperties("app")
    data class AppProps(val name: String, val mode: String, val timeout: Duration, val servers: List<Server>, val token: String?)

    @Test
    fun `plain documents become properties with the schema's defaults`(@TempDir dir: File) {
        File(dir, "application.novs").writeText(schema)
        File(dir, "application.nova").writeText("@schema acme.test/app@1.0.0\nname: api\nservers:\n  - host: a\n  - host: b\n    port: 9\n")
        val props = NovaPropertySourceLoader(emptyMap()).load("nova", FileSystemResource(File(dir, "application.nova"))).single()
        assertEquals("api", props.getProperty("name"))
        assertEquals("safe", props.getProperty("mode"))
        assertEquals("PT5S", props.getProperty("timeout"))
        assertEquals(8080.toBigInteger(), props.getProperty("servers[0].port"))
        assertEquals("b", props.getProperty("servers[1].host"))
    }

    @Test
    fun `sealed values and references open with the environment's keys`(@TempDir dir: File) {
        File(dir, "application.novs").writeText(schema)
        val pass = PassphraseKey("correct horse")
        val key = dev.novafile.nova.seal.DataKey.generate()
        val parsed = Schema.parse(schema)
        val clear = NovaText.parse("name: api\nservers: []\ntoken: s3cret\n")
        val sealed = Seal.seal(clear, parsed, key, false)
        val text = Seal.withSealLines("@schema acme.test/app@1.0.0\n", listOf(pass.wrap(key))) +
            NovaText.write(sealed).trimEnd() + "\ndb_password: @file(\"db\")\n"
        File(dir, "application-prod.nova").writeText(text)
        File(dir, "secrets").mkdir()
        File(dir, "secrets/db").writeText("hunter2\n")
        val resource = FileSystemResource(File(dir, "application-prod.nova"))
        val env = mapOf("NOVA_PASSPHRASE" to "correct horse", "NOVA_SECRETS_DIR" to File(dir, "secrets").path)
        val props = NovaPropertySourceLoader(env).load("nova", resource).single()
        assertEquals("s3cret", props.getProperty("token"))
        assertEquals("hunter2", props.getProperty("db_password"))

        val e = assertThrows<Exception> { NovaPropertySourceLoader(emptyMap()).load("nova", resource) }
        assertTrue(e.message!!.contains("identity"), e.message)
        File(dir, "application.novs").delete()
        assertThrows<IllegalArgumentException> { NovaPropertySourceLoader(env).load("nova", resource) }
    }

    @Configuration
    @EnableConfigurationProperties(AppProps::class)
    class App

    @Test
    fun `Spring binds application nova`(@TempDir dir: File) {
        // Without a schema next to it, the document is bound as written.
        File(dir, "application.nova").writeText("app:\n  name: api\n  mode: fast\n  timeout: 1m\n  servers:\n    - host: a\n      port: 1\n")
        val ctx = SpringApplicationBuilder(App::class.java).web(org.springframework.boot.WebApplicationType.NONE)
            .run("--spring.config.location=file:${dir.path}/application.nova")
        ctx.use {
            val p = it.getBean(AppProps::class.java)
            assertEquals("api", p.name)
            assertEquals("fast", p.mode)
            assertEquals(Duration.ofMinutes(1), p.timeout)
            assertEquals(listOf(Server("a", 1)), p.servers)
        }
    }
}
