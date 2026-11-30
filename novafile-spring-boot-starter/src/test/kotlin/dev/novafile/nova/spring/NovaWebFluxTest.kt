package dev.novafile.nova.spring

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientResponseException
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.time.Instant

@RestController
class StreamingController {
    @GetMapping("/ports/stream")
    fun ports(): Flux<Port> = Flux.just(Port("auth", 8080), Port("api", 3000))

    @GetMapping("/ports/slow")
    fun slow(): Flux<Port> = Flux.just(Port("auth", 8080)).concatWith(Mono.delay(java.time.Duration.ofSeconds(5)).map { Port("api", 3000) })
}

/** A reactive server and the application's `WebClient.Builder`, both speaking NOVA through the codecs. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["spring.main.web-application-type=reactive", "spring.jackson.property-naming-strategy=SNAKE_CASE", "nova.max-body-size=1KB"],
)
class NovaWebFluxTest {
    @LocalServerPort
    var port = 0

    @Autowired
    lateinit var builder: WebClient.Builder

    private val client by lazy { builder.baseUrl("http://localhost:$port").build() }
    private val deployments = listOf(
        Deployment("auth", 3, Instant.parse("2026-11-17T16:00:00Z"), setOf("public")),
        Deployment("api", 5, Instant.parse("2026-11-17T16:00:00Z"), setOf("edge")),
    )

    @Test
    fun `text and frames round-trip through server and client codecs`() {
        val text = client.post().uri("/deployments").contentType(NovaMediaTypes.TEXT).accept(NovaMediaTypes.TEXT)
            .bodyValue(deployments[0]).retrieve().bodyToMono(String::class.java).block()!!
        assertTrue(text.startsWith("service_name: auth\nreplicas: 4\ndeployed_at: @timestamp(\"2026-11-17T16:00:00Z\")"), text)

        val back = client.post().uri("/deployments/batch").contentType(NovaMediaTypes.FRAME).accept(NovaMediaTypes.FRAME)
            .bodyValue(deployments).retrieve().bodyToMono(object : ParameterizedTypeReference<List<Deployment>>() {}).block()
        assertEquals(deployments, back)
    }

    @Test
    fun `a Flux is written as one list, and read back element by element`() {
        val text = client.get().uri("/ports/stream").accept(NovaMediaTypes.TEXT).retrieve().bodyToMono(String::class.java).block()
        assertEquals("- id: auth\n  port: 8080\n- id: api\n  port: 3000\n", text)
        val ports = client.get().uri("/ports/stream").accept(NovaMediaTypes.TEXT).retrieve().bodyToFlux(Port::class.java).collectList().block()
        assertEquals(listOf(Port("auth", 8080), Port("api", 3000)), ports)
    }

    @Test
    fun `a Flux streams as NOVA Lines, both ways`() {
        val text = client.get().uri("/ports/stream").accept(NovaMediaTypes.LINES).retrieve().bodyToMono(String::class.java).block()
        assertEquals("@nova 0.2\n{id: auth, port: 8080}\n{id: api, port: 3000}\n@end 2\n", text)
        val ports = client.get().uri("/ports/stream").accept(NovaMediaTypes.LINES).retrieve().bodyToFlux(Port::class.java).collectList().block()
        assertEquals(listOf(Port("auth", 8080), Port("api", 3000)), ports)
        val echoed = client.post().uri("/ports").contentType(NovaMediaTypes.LINES).accept(NovaMediaTypes.LINES)
            .body(Flux.just(Port("web", 80)), Port::class.java).retrieve().bodyToFlux(Port::class.java).collectList().block()
        assertEquals(listOf(Port("web", 80)), echoed)
    }

    @Test
    fun `NOVA Lines records reach the client before the stream ends`() {
        val first = client.get().uri("/ports/slow").accept(NovaMediaTypes.LINES).retrieve().bodyToFlux(Port::class.java)
            .next().block(java.time.Duration.ofSeconds(3))
        assertEquals(Port("auth", 8080), first)
    }

    @Test
    fun `JSON stays the default`() {
        val response = client.post().uri("/deployments").contentType(NovaMediaTypes.TEXT).bodyValue(deployments[0])
            .retrieve().toEntity(String::class.java).block()!!
        assertTrue(MediaType.APPLICATION_JSON.isCompatibleWith(response.headers.contentType), "${response.headers.contentType}")
        // A client body without a content type is written as JSON, not NOVA.
        val echoed = client.post().uri("/deployments").bodyValue(deployments[0]).retrieve().bodyToMono(Deployment::class.java).block()
        assertEquals(deployments[0].copy(replicas = 4), echoed)
    }

    @Test
    fun `schema violations and oversized bodies are refused`() {
        val bad = assertThrowsStatus {
            client.post().uri("/checked").contentType(NovaMediaTypes.TEXT).accept(MediaType.APPLICATION_JSON)
                .bodyValue("service_name: \"\"\nreplicas: 50\ndeployed_at: 2026-11-17T16:00:00Z")
                .retrieve().bodyToMono(String::class.java).block()
        }
        assertEquals(HttpStatus.BAD_REQUEST, bad.statusCode)
        assertTrue("\"path\":\"replicas\"" in bad.responseBodyAsString && "\"path\":\"service_name\"" in bad.responseBodyAsString, bad.responseBodyAsString)

        val big = assertThrowsStatus {
            client.post().uri("/deployments").contentType(NovaMediaTypes.TEXT)
                .bodyValue("# " + "x".repeat(2000) + "\nservice_name: auth\nreplicas: 1\ndeployed_at: 2026-11-17T16:00:00Z\ntags: []")
                .retrieve().bodyToMono(String::class.java).block()
        }
        assertEquals(413, big.statusCode.value())

        // A collection target reads the whole body, so NOVA Lines are bounded by the size limit too.
        val manyLines = assertThrowsStatus {
            client.post().uri("/ports").contentType(NovaMediaTypes.LINES)
                .bodyValue((0 until 100).joinToString("\n") { "{id: service-$it, port: $it}" })
                .retrieve().bodyToMono(String::class.java).block()
        }
        assertEquals(413, manyLines.statusCode.value())
    }

    private fun assertThrowsStatus(f: () -> Unit): WebClientResponseException =
        org.junit.jupiter.api.assertThrows<WebClientResponseException> { f() }
}
