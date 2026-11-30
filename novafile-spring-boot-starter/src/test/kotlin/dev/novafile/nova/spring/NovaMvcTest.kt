package dev.novafile.nova.spring

import dev.novafile.nova.NovaBinary
import dev.novafile.nova.NovaText
import dev.novafile.nova.RecordValue
import dev.novafile.nova.StringValue
import dev.novafile.nova.jackson.NovaMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import dev.novafile.nova.schema.NovaSchema
import java.time.Instant

data class Deployment(val serviceName: String, val replicas: Int, val deployedAt: Instant, val tags: Set<String>)

@Suppress("EnumEntryName")
enum class Status { active, draining }

@NovaSchema("schemas/deployment.novs")
data class CheckedDeployment(val serviceName: String, val replicas: Int, val status: Status, val deployedAt: Instant)

@SpringBootApplication
class TestApp

@RestController
class DeploymentController {
    @PostMapping("/deployments")
    fun echo(@RequestBody d: Deployment): Deployment = d.copy(replicas = d.replicas + 1)

    @PostMapping("/deployments/batch")
    fun echoAll(@RequestBody ds: List<Deployment>): List<Deployment> = ds

    @PostMapping("/checked")
    fun checked(@RequestBody d: CheckedDeployment): CheckedDeployment = d

    @PostMapping("/checked/batch")
    fun checkedBatch(@RequestBody ds: List<CheckedDeployment>): List<CheckedDeployment> = ds

    @PostMapping("/ports")
    fun echoPorts(@RequestBody ps: List<Port>): List<Port> = ps
}

data class Port(val id: String, val port: Int)

@SpringBootTest(properties = ["spring.jackson.property-naming-strategy=SNAKE_CASE", "nova.max-body-size=1KB"])
@AutoConfigureMockMvc
class NovaMvcTest {
    @Autowired
    lateinit var mvc: MockMvc

    @Autowired
    lateinit var nova: NovaMapper

    private val body = """
        service_name: auth
        replicas: 2
        deployed_at: 2026-11-17T16:00:00Z
        tags: [public, edge]
    """.trimIndent()

    @Test
    fun `reads and writes NOVA text, with the application's Jackson settings`() {
        val text = mvc.post("/deployments") {
            contentType = NovaMediaTypes.TEXT
            accept = NovaMediaTypes.TEXT
            content = body
        }.andExpect {
            status { isOk() }
            content { contentTypeCompatibleWith(NovaMediaTypes.TEXT) }
        }.andReturn().response.contentAsString
        assertTrue(text.startsWith("service_name: auth\nreplicas: 3\n"), text)
        // Compared as values: set order is not part of the value.
        val expected = "service_name: auth\nreplicas: 3\ndeployed_at: @timestamp(\"2026-11-17T16:00:00Z\")\ntags: @set[public, edge]\n"
        assertEquals(NovaText.parse(expected), NovaText.parse(text))
    }

    @Test
    fun `JSON stays the default response format`() {
        for (accept in listOf(null, MediaType.ALL)) {
            mvc.post("/deployments") {
                contentType = NovaMediaTypes.TEXT
                accept?.let { this.accept = it }
                content = body
            }.andExpect {
                status { isOk() }
                content { contentTypeCompatibleWith(MediaType.APPLICATION_JSON) }
                jsonPath("$.service_name") { value("auth") }
            }
        }
    }

    @Test
    fun `reads and writes binary frames`() {
        val frame = NovaBinary.writeFrame(NovaText.parse(body))
        val bytes = mvc.post("/deployments") {
            contentType = NovaMediaTypes.FRAME
            accept = NovaMediaTypes.FRAME
            content = frame
        }.andExpect {
            status { isOk() }
            content { contentType(NovaMediaTypes.FRAME) }
        }.andReturn().response.contentAsByteArray
        val v = NovaBinary.readFrame(bytes).value as RecordValue
        assertEquals(StringValue("auth"), v["service_name"])
        assertEquals(NovaText.parse("a: 3").let { (it as RecordValue)["a"] }, v["replicas"])
    }

    @Test
    fun `malformed or mismatched NOVA is a bad request`() {
        for (bad in listOf("service_name: [", "service_name: auth\nreplicas: lots\ndeployed_at: 2026-11-17T16:00:00Z\ntags: []")) {
            mvc.post("/deployments") {
                contentType = NovaMediaTypes.TEXT
                content = bad
            }.andExpect { status { isBadRequest() } }
        }
        mvc.post("/deployments") {
            contentType = NovaMediaTypes.TEXT
            content = byteArrayOf('a'.code.toByte(), ':'.code.toByte(), ' '.code.toByte(), 0xC3.toByte())
        }.andExpect { status { isBadRequest() } }
    }

    @Test
    fun `a declared schema resolves the body before binding`() {
        // `status` is absent: the schema's default `!active` fills it in; `deployed_at` is a plain string.
        mvc.post("/checked") {
            contentType = NovaMediaTypes.TEXT
            accept = NovaMediaTypes.TEXT
            content = "@schema deployment@1.0.0\nservice_name: auth\nreplicas: 2\ndeployed_at: 2026-11-17T16:00:00Z"
        }.andExpect {
            status { isOk() }
            content { string(org.hamcrest.Matchers.containsString("status: !active")) }
        }
    }

    @Test
    fun `schema violations answer 400 with every issue and its path`() {
        mvc.post("/checked") {
            contentType = NovaMediaTypes.TEXT
            accept = MediaType.APPLICATION_JSON
            content = "service_name: \"\"\nreplicas: 50\nstatus: exploded\ndeployed_at: yesterday\nextra: 1"
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.title") { value("NOVA schema violation") }
            jsonPath("$.issues[*].path") { value(org.hamcrest.Matchers.containsInAnyOrder("service_name", "replicas", "status", "deployed_at", "extra")) }
        }
        // A document written against another major version is refused before resolution (§6.7).
        mvc.post("/checked") {
            contentType = NovaMediaTypes.TEXT
            accept = MediaType.APPLICATION_JSON
            content = "@schema deployment@2.0.0\nservice_name: auth\nreplicas: 2\ndeployed_at: 2026-11-17T16:00:00Z"
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.issues[0].path") { value(".") }
        }
    }

    @Test
    fun `lists read and write as NOVA Lines`() {
        val text = mvc.post("/ports") {
            contentType = NovaMediaTypes.LINES
            accept = NovaMediaTypes.LINES
            content = "@nova 0.2\n@columns {id, port}\nauth, 8080\napi, 3000\n@end 2\n"
        }.andExpect {
            status { isOk() }
            content { contentTypeCompatibleWith(NovaMediaTypes.LINES) }
        }.andReturn().response.contentAsString
        assertEquals("@nova 0.2\n{id: auth, port: 8080}\n{id: api, port: 3000}\n@end 2\n", text)
        // A malformed line fails the whole body.
        mvc.post("/ports") {
            contentType = NovaMediaTypes.LINES
            content = "{id: auth, port: 8080}\n{id: [\n"
        }.andExpect { status { isBadRequest() } }
    }

    @Test
    fun `a schema on the element class applies to every element of a list`() {
        mvc.post("/checked/batch") {
            contentType = NovaMediaTypes.TEXT
            accept = MediaType.APPLICATION_JSON
            content = "- {service_name: auth, replicas: 2, deployed_at: 2026-11-17T16:00:00Z}\n- {service_name: api, replicas: 50, deployed_at: 2026-11-17T16:00:00Z}"
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.issues[0].path") { value("[1].replicas") }
        }
    }

    @Test
    fun `bodies beyond nova_max-body-size are refused with 413`() {
        val padding = "# " + "x".repeat(1100) + "\n"
        mvc.post("/deployments") {
            contentType = NovaMediaTypes.TEXT
            content = padding + body
        }.andExpect { status { isPayloadTooLarge() } }
        mvc.post("/deployments") {
            contentType = NovaMediaTypes.FRAME
            content = NovaBinary.writeFrame(NovaText.parse(body.replace("auth", "a".repeat(1100))))
        }.andExpect { status { isPayloadTooLarge() } }
    }

    @Test
    fun `the NovaMapper bean is derived from the application's JsonMapper`() {
        assertTrue("service_name: auth" in nova.writeValueAsString(Deployment("auth", 1, Instant.EPOCH, emptySet())))
    }
}
