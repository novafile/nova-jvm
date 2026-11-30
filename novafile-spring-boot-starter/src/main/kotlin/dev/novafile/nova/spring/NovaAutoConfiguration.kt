package dev.novafile.nova.spring

import dev.novafile.nova.Profile
import dev.novafile.nova.jackson.NovaMapper
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.http.converter.autoconfigure.ClientHttpMessageConvertersCustomizer
import org.springframework.boot.http.converter.autoconfigure.ServerHttpMessageConvertersCustomizer
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.http.converter.HttpMessageConverter
import org.springframework.util.unit.DataSize
import tools.jackson.databind.json.JsonMapper

/** Settings of the NOVA HTTP message converters (`nova.*`). */
@ConfigurationProperties("nova")
class NovaProperties(
    /** Layout of NOVA text that is written: `human`, `compact` (tables, for LLMs) or `canonical`. */
    val profile: Profile = Profile.HUMAN,
    /** Largest NOVA body that is read, in requests and in client responses; longer bodies are refused (HTTP 413). */
    val maxBodySize: DataSize = DataSize.ofBytes(DEFAULT_MAX_BODY_SIZE),
)

/**
 * Registers a [NovaMapper] derived from the application's Jackson [JsonMapper] (so naming strategies and
 * modules carry over), and the NOVA text and frame converters for Spring MVC and for HTTP clients such as
 * `RestClient`.
 *
 * The converters are appended after the defaults: JSON stays the format for requests without an `Accept`
 * header or accepting any type, and NOVA is used when a peer asks for it or sends it.
 */
@AutoConfiguration(after = [JacksonAutoConfiguration::class])
@ConditionalOnClass(JsonMapper::class, ServerHttpMessageConvertersCustomizer::class)
@EnableConfigurationProperties(NovaProperties::class)
class NovaAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    fun novaMapper(jsonMapper: ObjectProvider<JsonMapper>): NovaMapper = NovaMapper(jsonMapper.getIfAvailable { JsonMapper() })

    @Bean
    fun novaServerHttpMessageConvertersCustomizer(mapper: NovaMapper, properties: NovaProperties) =
        ServerHttpMessageConvertersCustomizer { builder ->
            builder.configureMessageConvertersList { it.addAll(converters(mapper, properties)) }
        }

    @Bean
    fun novaClientHttpMessageConvertersCustomizer(mapper: NovaMapper, properties: NovaProperties) =
        ClientHttpMessageConvertersCustomizer { builder ->
            builder.configureMessageConvertersList { it.addAll(converters(mapper, properties)) }
        }

    /** Answers bodies that violate a declared `@NovaSchema` with 400 and the list of issues. */
    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnMissingBean
    fun novaSchemaViolationAdvice() = NovaSchemaViolationAdvice()

    private fun converters(mapper: NovaMapper, properties: NovaProperties): List<HttpMessageConverter<*>> {
        val codec = NovaBodyCodec(mapper, properties.profile, properties.maxBodySize.toBytes())
        return listOf(NovaHttpMessageConverter(codec), NovaFrameHttpMessageConverter(codec))
    }
}
