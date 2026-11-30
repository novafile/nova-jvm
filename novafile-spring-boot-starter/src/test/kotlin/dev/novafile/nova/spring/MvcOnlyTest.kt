package dev.novafile.nova.spring

import dev.novafile.nova.jackson.NovaMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.http.converter.autoconfigure.ServerHttpMessageConvertersCustomizer
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.runner.WebApplicationContextRunner
import org.springframework.http.converter.HttpMessageConverters

/** The classpath of a Spring MVC application without Reactor or the reactive codec module. */
class MvcOnlyTest {
    @Test
    fun `starts and registers the three converters without WebFlux`() {
        WebApplicationContextRunner()
            .withClassLoader(FilteredClassLoader("reactor.core", "org.springframework.boot.http.codec"))
            .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration::class.java, NovaAutoConfiguration::class.java))
            .run { ctx ->
                ctx.getBean(NovaMapper::class.java)
                assertEquals(0, ctx.getBeanNamesForType(NovaServerCodecOrder::class.java).size)
                val builder = HttpMessageConverters.forServer()
                ctx.getBeansOfType(ServerHttpMessageConvertersCustomizer::class.java).values.forEach { it.customize(builder) }
                val nova = builder.build().filter { it is AbstractNovaHttpMessageConverter }.map { it.javaClass.simpleName }
                assertEquals(listOf("NovaHttpMessageConverter", "NovaFrameHttpMessageConverter", "NovaLinesHttpMessageConverter"), nova)
            }
    }
}
