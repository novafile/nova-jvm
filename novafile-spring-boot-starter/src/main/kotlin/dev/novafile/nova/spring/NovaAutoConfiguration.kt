package dev.novafile.nova.spring

import dev.novafile.nova.jackson.NovaMapper
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.http.converter.autoconfigure.ServerHttpMessageConvertersCustomizer
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration
import org.springframework.context.annotation.Bean
import tools.jackson.databind.json.JsonMapper

/**
 * Registers a [NovaMapper] derived from the application's Jackson [JsonMapper] (so naming strategies and
 * modules carry over), and the NOVA text and frame converters for Spring MVC.
 *
 * The converters are appended after the defaults: JSON stays the response format for requests without an
 * `Accept` header or accepting any type, and NOVA is used when a client asks for it or sends it.
 */
@AutoConfiguration(after = [JacksonAutoConfiguration::class])
@ConditionalOnClass(JsonMapper::class, ServerHttpMessageConvertersCustomizer::class)
class NovaAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    fun novaMapper(jsonMapper: ObjectProvider<JsonMapper>): NovaMapper = NovaMapper(jsonMapper.getIfAvailable { JsonMapper() })

    @Bean
    fun novaServerHttpMessageConvertersCustomizer(mapper: NovaMapper) = ServerHttpMessageConvertersCustomizer { builder ->
        builder.configureMessageConvertersList { converters ->
            converters.add(NovaHttpMessageConverter(mapper))
            converters.add(NovaFrameHttpMessageConverter(mapper))
        }
    }
}
