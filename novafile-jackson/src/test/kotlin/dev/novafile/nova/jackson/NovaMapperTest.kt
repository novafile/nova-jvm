package dev.novafile.nova.jackson

import dev.novafile.nova.NovaBinary
import dev.novafile.nova.NovaText
import dev.novafile.nova.Profile
import dev.novafile.nova.Rational
import dev.novafile.nova.RecordValue
import dev.novafile.nova.SetValue
import dev.novafile.nova.TimestampValue
import dev.novafile.nova.Value
import dev.novafile.nova.VariantValue
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JacksonException
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule

import java.math.BigDecimal
import java.time.Duration
import java.time.Instant

@Suppress("EnumEntryName")
enum class Status { active, draining }

data class Service(val id: String, val port: Int, val replicas: Int = 1, val tags: Set<String> = emptySet())

data class Infra(
    val environment: String,
    val deployedAt: Instant,
    val timeout: Duration,
    val price: BigDecimal,
    val ratio: Rational,
    val load: Double,
    val status: Status,
    val services: List<Service>,
    val labels: Map<String, String>,
    val blob: ByteArray,
    val note: String?,
) {
    private fun fields() = listOf(environment, deployedAt, timeout, price, ratio, load, status, services, labels, note)
    override fun equals(other: Any?) = other is Infra && other.fields() == fields() && other.blob.contentEquals(blob)
    override fun hashCode() = fields().hashCode()
}

data class D(val d: Double)
data class F(val f: Float)
data class L(val l: Long)
data class I(val i: Int)

data class Holder(val v: Value)

@JvmRecord
data class Point(val x: Long, val y: Long)

class NovaMapperTest {
    private val nova = NovaMapper(JsonMapper.builder().addModule(KotlinModule.Builder().build()).build())

    private val infra = Infra(
        environment = "production",
        deployedAt = Instant.parse("2026-11-17T16:00:00Z"),
        timeout = Duration.ofMinutes(90),
        price = BigDecimal("12.5"), // decimals are normalized: scale is not part of the value (§2.3)
        ratio = Rational(22, 7),
        load = 0.75,
        status = Status.active,
        services = listOf(Service("auth", 8080, 3, setOf("public", "edge")), Service("api", 3000)),
        labels = mapOf("team" to "core"),
        blob = byteArrayOf(0, -1, 7),
        note = null,
    )

    @Test
    fun `objects map to NOVA kinds and round-trip through text and frames`() {
        val text = nova.writeValueAsString(infra)
        for (s in listOf("deployedAt: @timestamp(\"2026-11-17T16:00:00Z\")", "timeout: @duration(\"1h30m\")", "price: @decimal(\"12.5\")", "ratio: 22/7", "status: !active", "@set[public, edge]", "blob: @bytes(\"AP8H\")", "note: null")) {
            assertTrue(s in text, "missing `$s` in:\n$text")
        }
        assertEquals(infra, nova.readValue<Infra>(text))
        for (p in Profile.entries) assertEquals(infra, nova.readValue<Infra>(nova.writeValueAsString(infra, p)))
        assertEquals(infra, nova.readFrame<Infra>(nova.writeValueAsFrame(infra)))

        val v = nova.toValue(infra) as RecordValue
        assertInstanceOf(TimestampValue::class.java, v["deployedAt"])
        assertEquals(VariantValue("active"), v["status"])
        assertInstanceOf(SetValue::class.java, ((v["services"] as dev.novafile.nova.ListValue).items[0] as RecordValue)["tags"])
    }

    @Test
    fun `schema-free spellings resolve into typed fields`() {
        val text = """
            environment: production
            deployedAt: 2026-11-17T18:00:00+02:00
            timeout: PT1H30M
            price: "12.5"
            ratio: 22/7
            load: 0.75
            status: active
            services[2]{id,port,replicas,tags}:
              auth, 8080, 3, [public, edge]
              api, 3000, ,
            labels: {team: core}
            blob: @bytes("AP8H")
            note: null
        """.trimIndent()
        assertEquals(infra, nova.readValue<Infra>(text))
    }

    @Test
    fun `lossy narrowing is refused`() {
        assertThrows<JacksonException> { nova.readValue<D>("d: @decimal(\"0.1\")") }
        assertThrows<JacksonException> { nova.readValue<D>("d: 1/3") }
        assertThrows<JacksonException> { nova.readValue<D>("d: 9007199254740993") }
        assertThrows<JacksonException> { nova.readValue<F>("f: 16777217") }
        assertThrows<JacksonException> { nova.readValue<L>("l: 9223372036854775808") }
        assertThrows<JacksonException> { nova.readValue<I>("i: 1.5") }
        assertThrows<JacksonException> { nova.readValue<I>("i: \"8080\"") }
        assertThrows<JacksonException> { nova.readValue<DoubleArray>("- 0.5\n- @decimal(\"0.1\")") }
        assertThrows<JacksonException> { nova.readValue<DoubleArray>("- 9007199254740993") }
        assertThrows<JacksonException> { nova.readValue<FloatArray>("- 16777217") }
        assertArrayEquals(doubleArrayOf(0.5, 2.0), nova.readValue<DoubleArray>("- 0.5\n- 2"))
        assertEquals(D(9007199254740992.0), nova.readValue<D>("d: 9007199254740992"))
        assertEquals(D(0.5), nova.readValue<D>("d: 0.5"))
    }

    @Test
    fun `binding errors carry the path`() {
        val e = assertThrows<JacksonException> { nova.readValue<Infra>(NovaText.write(nova.toValue(infra)).replace("port: 3000", "port: [1]")) }
        assertTrue("services" in e.message!! && "port" in e.message!!, e.message)
    }

    @Test
    fun `records, plain values and Value fields`() {
        assertEquals(Point(1, -2), nova.readValue<Point>("x: 1\ny: -2"))
        assertEquals("x: 1\ny: -2\n", nova.writeValueAsString(Point(1, -2)))
        assertEquals(listOf(1, 2), nova.readValue<List<Int>>("- 1\n- 2"))
        val v = nova.readValue<Value>("a: @timestamp(\"2026-11-17T16:00:00Z\")")
        assertEquals(NovaText.parse("a: @timestamp(\"2026-11-17T16:00:00Z\")"), v)
        // `Any` targets get plain Java collections, not the NOVA value.
        assertEquals(mapOf("a" to listOf(1, 2)), nova.readValue<Any>("a: [1, 2]"))
        // Nested Value fields receive the JSON-mapped form (§11.1): NOVA-only kinds arrive as text or arrays.
        assertEquals(Holder(NovaText.parse("[\"2026-11-17T16:00:00Z\", [1, 2]]")), nova.readValue<Holder>("v: [@timestamp(\"2026-11-17T16:00:00Z\"), @set[1, 2]]"))
        assertEquals("v: @set[1, 2]\n", nova.writeValueAsString(Holder(NovaText.parse("@set[1, 2]"))))
    }

    @Test
    fun `the base mapper keeps writing plain JSON`() {
        val base = JsonMapper()
        NovaMapper(base)
        assertEquals("\"PT1H30M\"", base.writeValueAsString(Duration.ofMinutes(90)))
    }

    @Test
    fun `frames carry a schema reference`() {
        val bytes = nova.writeValueAsFrame(Point(1, 2), schema = "point@1.0.0", canonical = true)
        assertEquals("point@1.0.0", NovaBinary.readFrame(bytes).schema)
        assertArrayEquals(nova.toValue(Point(1, 2)).canonicalBytes(), NovaBinary.readFrame(bytes).value.canonicalBytes())
    }
}
