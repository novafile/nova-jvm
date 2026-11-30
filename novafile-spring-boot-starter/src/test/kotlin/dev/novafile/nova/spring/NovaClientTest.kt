package dev.novafile.nova.spring

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.boot.restclient.RestTemplateBuilder
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.web.client.RestClient
import java.time.Instant

/** A real server and the application's `RestClient.Builder`, both speaking NOVA; text in the compact profile. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["nova.profile=compact"])
class NovaClientTest {
    @LocalServerPort
    var port = 0

    @Autowired
    lateinit var builder: RestClient.Builder

    @Autowired
    lateinit var templateBuilder: RestTemplateBuilder

    private val deployments = listOf(
        Deployment("auth", 3, Instant.parse("2026-11-17T16:00:00Z"), setOf("public")),
        Deployment("api", 5, Instant.parse("2026-11-17T16:00:00Z"), setOf("edge")),
    )

    @Test
    fun `RestClient sends and receives NOVA, written in the configured profile`() {
        val client = builder.baseUrl("http://localhost:$port").build()

        // Compact: a list of records with scalar fields becomes a table.
        val text = client.post().uri("/ports")
            .contentType(NovaMediaTypes.TEXT).accept(NovaMediaTypes.TEXT)
            .body(listOf(Port("auth", 8080), Port("api", 3000)))
            .retrieve().body(String::class.java)
        assertEquals("[2]{id,port}:\n  auth,8080\n  api,3000\n", text)

        val back = client.post().uri("/deployments/batch")
            .contentType(NovaMediaTypes.FRAME).accept(NovaMediaTypes.FRAME)
            .body(deployments)
            .retrieve().body(object : ParameterizedTypeReference<List<Deployment>>() {})
        assertEquals(deployments, back)
    }

    @Test
    fun `RestTemplate sends and receives NOVA`() {
        val template = templateBuilder.rootUri("http://localhost:$port").build()
        for (type in listOf(NovaMediaTypes.TEXT, NovaMediaTypes.FRAME)) {
            val headers = HttpHeaders().apply {
                contentType = type
                accept = listOf(type)
            }
            val response = template.exchange(
                "/deployments/batch",
                HttpMethod.POST,
                HttpEntity(deployments, headers),
                object : ParameterizedTypeReference<List<Deployment>>() {},
            )
            assertTrue(type.isCompatibleWith(response.headers.contentType), "$type: ${response.headers.contentType}")
            assertEquals(deployments, response.body)
        }
    }
}
