package dev.novafile.nova.spring

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import org.springframework.util.unit.DataSize
import tools.jackson.databind.json.JsonMapper

/**
 * `spring-configuration-metadata.json` is written by hand, because Spring's annotation processor does not
 * run on Kotlin. This keeps it in step with [NovaProperties]: the same properties, types and defaults.
 */
class ConfigurationMetadataTest {
    private val metadata = javaClass.getResourceAsStream("/META-INF/spring-configuration-metadata.json")!!.use(JsonMapper()::readTree)
    private val defaults = NovaProperties()

    @Test
    fun `metadata lists exactly the properties of NovaProperties, with their types`() {
        val documented = metadata["properties"].associate { it["name"].asString() to it["type"].asString() }
        val actual = NovaProperties::class.java.declaredFields.associate { f ->
            "nova." + f.name.replace(Regex("([A-Z])")) { "-" + it.value.lowercase() } to f.type.name
        }
        assertEquals(actual, documented)
        metadata["properties"].forEach { assertFalse(it["description"].asString().isBlank(), it["name"].asString()) }
    }

    @Test
    fun `documented defaults bind to the actual defaults`() {
        val values = metadata["properties"].associate { it["name"].asString() to it["defaultValue"].asString() }
        val bound = Binder(MapConfigurationPropertySource(values)).bind("nova", NovaProperties::class.java).get()
        assertEquals(defaults.profile, bound.profile)
        assertEquals(defaults.maxBodySize, bound.maxBodySize)
        assertEquals(DataSize.ofMegabytes(10), bound.maxBodySize)
    }
}
