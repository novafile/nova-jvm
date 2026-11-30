package dev.novafile.nova.spring

import dev.novafile.nova.NovaException
import dev.novafile.nova.schema.Issue
import dev.novafile.nova.schema.SchemaViolationException
import org.reactivestreams.Publisher
import org.springframework.core.ResolvableType
import org.springframework.core.codec.AbstractDataBufferDecoder
import org.springframework.core.codec.AbstractEncoder
import org.springframework.core.codec.DecodingException
import org.springframework.core.codec.EncodingException
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferFactory
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.util.MimeType
import org.springframework.web.server.ServerWebInputException
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import tools.jackson.core.JacksonException

/**
 * Text, bytes and buffers are left to Spring's string and resource codecs, as Spring MVC's string converter
 * takes them before any NOVA converter: a `String` body is sent and received as it is.
 */
private fun raw(t: ResolvableType): Boolean {
    val c = t.toClass()
    return CharSequence::class.java.isAssignableFrom(c) || c == ByteArray::class.java || DataBuffer::class.java.isAssignableFrom(c) ||
        java.nio.ByteBuffer::class.java.isAssignableFrom(c) || org.springframework.core.io.Resource::class.java.isAssignableFrom(c)
}

/** The reactive counterpart of [NovaSchemaViolationException]; WebFlux answers it with 400 and the issues. */
class NovaReactiveSchemaViolationException(val issues: List<Issue>, cause: Throwable? = null) :
    ServerWebInputException("NOVA does not satisfy its schema:\n" + issues.joinToString("\n"), null, cause)

/**
 * Decodes NOVA text ([frame] false) or binary frames ([frame] true) for WebFlux and WebClient. The body is
 * aggregated up to the codec's size limit (larger bodies fail with `DataBufferLimitException`, HTTP 413) and
 * decoded as one document; a `Flux` target receives the elements of a list document.
 */
class NovaDecoder(private val codec: NovaBodyCodec, private val frame: Boolean) :
    AbstractDataBufferDecoder<Any>(*(if (frame) arrayOf(NovaMediaTypes.FRAME) else arrayOf(NovaMediaTypes.TEXT, NovaMediaTypes.TEXT_SUFFIXED))) {

    init {
        maxInMemorySize = codec.maxBodySize.toInt()
    }

    override fun canDecode(elementType: ResolvableType, mimeType: MimeType?) = !raw(elementType) && super.canDecode(elementType, mimeType)

    override fun decode(input: Publisher<DataBuffer>, elementType: ResolvableType, mimeType: MimeType?, hints: MutableMap<String, Any>?): Flux<Any> =
        decodeToMono(input, ResolvableType.forClassWithGenerics(List::class.java, elementType), mimeType, hints)
            .flatMapIterable<Any> { list -> (list as List<*>).map { it ?: throw DecodingException("null element in a NOVA list") } }

    override fun decodeDataBuffer(buffer: DataBuffer, targetType: ResolvableType, mimeType: MimeType?, hints: MutableMap<String, Any>?): Any {
        val bytes = ByteArray(buffer.readableByteCount())
        buffer.read(bytes)
        DataBufferUtils.release(buffer)
        val type = codec.mapper.constructType(targetType.type)
        return try {
            if (frame) codec.readFrame(bytes, type) else codec.readText(bytes, mimeType?.charset ?: Charsets.UTF_8, type)
        } catch (e: NovaException) {
            throw DecodingException("Invalid NOVA: ${e.message}", e)
        } catch (e: SchemaViolationException) {
            throw NovaReactiveSchemaViolationException(e.issues, e)
        } catch (e: JacksonException) {
            throw DecodingException("NOVA does not match ${type.typeName}: ${e.originalMessage}", e)
        }
    }
}

/**
 * Encodes values as NOVA text ([frame] false) or binary frames ([frame] true) for WebFlux and WebClient. A
 * `Mono` becomes one document; a `Flux` is collected and written as one list document.
 */
class NovaEncoder @JvmOverloads constructor(
    private val codec: NovaBodyCodec,
    private val frame: Boolean,
    /** Encode only when NOVA is asked for explicitly: for clients, so a body without a content type stays JSON. */
    private val explicitOnly: Boolean = false,
) :
    // Without a charset parameter: WebFlux ranks producible types by specificity, and a parameter would rank NOVA
    // above application/json for clients that accept anything.
    AbstractEncoder<Any>(*(if (frame) arrayOf(NovaMediaTypes.FRAME) else arrayOf(MimeType("application", "nova"), MimeType("application", "*+nova")))) {

    override fun canEncode(elementType: ResolvableType, mimeType: MimeType?) =
        !raw(elementType) && (mimeType != null || !explicitOnly) && super.canEncode(elementType, mimeType)

    override fun encode(
        input: Publisher<out Any>,
        bufferFactory: DataBufferFactory,
        elementType: ResolvableType,
        mimeType: MimeType?,
        hints: MutableMap<String, Any>?,
    ): Flux<DataBuffer> = if (input is Mono) {
        Mono.from(input).map { encodeValue(it, bufferFactory, elementType, mimeType, hints) }.flux()
    } else {
        Flux.from(input).collectList()
            .map { encodeValue(it, bufferFactory, ResolvableType.forClassWithGenerics(List::class.java, elementType), mimeType, hints) }
            .flux()
    }

    override fun encodeValue(value: Any, bufferFactory: DataBufferFactory, valueType: ResolvableType, mimeType: MimeType?, hints: MutableMap<String, Any>?): DataBuffer {
        val type = codec.mapper.constructType(valueType.type).takeIf { it.rawClass.isInstance(value) }
        val bytes = try {
            if (frame) codec.writeFrame(value, type) else codec.writeText(value, type, mimeType?.charset ?: Charsets.UTF_8)
        } catch (e: RuntimeException) {
            throw EncodingException("Could not write NOVA: ${e.message}", e)
        }
        return bufferFactory.wrap(bytes)
    }
}

/**
 * Moves the NOVA writers of the server codec configurer after the JSON writer. Spring places custom codecs ahead
 * of the default ones, which would make NOVA the response format for clients that accept anything; Spring MVC
 * appends the NOVA converters after the defaults, and this keeps WebFlux the same.
 */
class NovaServerCodecOrder : org.springframework.beans.factory.config.BeanPostProcessor {
    override fun postProcessAfterInitialization(bean: Any, beanName: String): Any =
        if (bean is org.springframework.http.codec.ServerCodecConfigurer) Reordered(bean) else bean

    private class Reordered(private val delegate: org.springframework.http.codec.ServerCodecConfigurer) :
        org.springframework.http.codec.ServerCodecConfigurer by delegate {
        override fun getWriters(): List<org.springframework.http.codec.HttpMessageWriter<*>> {
            val writers = delegate.writers
            val nova = writers.filter { (it as? org.springframework.http.codec.EncoderHttpMessageWriter<*>)?.encoder.let { e -> e is NovaEncoder || e is NovaLinesEncoder } }
            val rest = writers - nova.toSet()
            // Right after the JSON writer; without one, before the final catch-all string writer.
            val json = rest.indexOfLast { w -> w.writableMediaTypes.any { it.type == "application" && it.subtype == "json" } }
            val at = if (json >= 0) json + 1 else maxOf(rest.size - 1, 0)
            return rest.subList(0, at) + nova + rest.subList(at, rest.size)
        }

        override fun clone(): org.springframework.http.codec.ServerCodecConfigurer = Reordered(delegate.clone())
    }
}

/**
 * Decodes NOVA Lines (`application/nova-lines`) as a stream: each record is decoded and emitted as soon as its
 * line arrives, so a `Flux<T>` consumer sees records while the body is still being received. Malformed lines fail
 * the stream; a [dev.novafile.nova.schema.NovaSchema] on the element class is applied to every record.
 */
class NovaLinesDecoder(private val codec: NovaBodyCodec) : org.springframework.core.codec.AbstractDecoder<Any>(NovaMediaTypes.LINES) {
    private val lines = org.springframework.core.codec.StringDecoder.allMimeTypes(listOf("\n"), true).apply {
        maxInMemorySize = codec.maxBodySize.toInt()
    }

    override fun canDecode(elementType: ResolvableType, mimeType: MimeType?) =
        !raw(elementType) && mimeType != null && super.canDecode(elementType, mimeType)

    override fun decode(input: Publisher<DataBuffer>, elementType: ResolvableType, mimeType: MimeType?, hints: MutableMap<String, Any>?): Flux<Any> =
        Flux.defer {
            val reader = dev.novafile.nova.NovaLines.Reader()
            val element = codec.mapper.constructType(elementType.type)
            var index = 0L
            lines.decode(input, ResolvableType.forClass(String::class.java), mimeType, hints).concatMap { line ->
                try {
                    val record = reader.line(line) ?: return@concatMap Mono.empty<Any>()
                    Mono.just(codec.mapper.fromValue<Any>(codec.record(record, element, index++), element))
                } catch (e: IllegalArgumentException) {
                    Mono.error(DecodingException("Invalid NOVA Lines, line ${reader.lineNumber}: ${e.message}", e))
                } catch (e: NovaException) {
                    Mono.error(DecodingException("Invalid NOVA Lines, line ${reader.lineNumber}: ${e.reason}", e))
                } catch (e: SchemaViolationException) {
                    Mono.error(NovaReactiveSchemaViolationException(e.issues, e))
                } catch (e: JacksonException) {
                    Mono.error(DecodingException("NOVA Lines record ${index - 1} does not match ${element.typeName}: ${e.originalMessage}", e))
                }
            }
        }

    /**
     * A collection target is read whole, bounded by the size limit (`DataBufferLimitException`, HTTP 413); only a
     * `Flux` target streams, bounded per line.
     */
    override fun decodeToMono(input: Publisher<DataBuffer>, elementType: ResolvableType, mimeType: MimeType?, hints: MutableMap<String, Any>?): Mono<Any> =
        DataBufferUtils.join(input, codec.maxBodySize.toInt()).map { buffer ->
            val bytes = ByteArray(buffer.readableByteCount())
            buffer.read(bytes)
            DataBufferUtils.release(buffer)
            val type = codec.mapper.constructType(elementType.type)
            try {
                codec.readLines(bytes, mimeType?.charset ?: Charsets.UTF_8, type)
            } catch (e: NovaException) {
                throw DecodingException("Invalid NOVA Lines: ${e.message}", e)
            } catch (e: IllegalArgumentException) {
                throw DecodingException("Invalid NOVA Lines: ${e.message}", e)
            } catch (e: SchemaViolationException) {
                throw NovaReactiveSchemaViolationException(e.issues, e)
            } catch (e: JacksonException) {
                throw DecodingException("NOVA Lines do not match ${type.typeName}: ${e.originalMessage}", e)
            }
        }
}

/**
 * Encodes a `Flux` (or a collection) as NOVA Lines, one line per element, flushed as each is emitted: a header,
 * the records, and an `@end` trailer with the count once the source completes.
 */
class NovaLinesEncoder @JvmOverloads constructor(
    private val codec: NovaBodyCodec,
    /** Encode only when NOVA Lines is asked for explicitly: for clients, so a body without a content type stays JSON. */
    private val explicitOnly: Boolean = false,
) : AbstractEncoder<Any>(MimeType("application", "nova-lines")), org.springframework.http.codec.HttpMessageEncoder<Any> {

    override fun canEncode(elementType: ResolvableType, mimeType: MimeType?) =
        !raw(elementType) && (mimeType != null || !explicitOnly) && super.canEncode(elementType, mimeType)

    override fun getStreamingMediaTypes(): List<org.springframework.http.MediaType> = listOf(org.springframework.http.MediaType("application", "nova-lines"))

    override fun encode(input: Publisher<out Any>, bufferFactory: DataBufferFactory, elementType: ResolvableType, mimeType: MimeType?, hints: MutableMap<String, Any>?): Flux<DataBuffer> {
        val charset = mimeType?.charset ?: Charsets.UTF_8
        val element = codec.mapper.constructType(elementType.type)
        fun buffer(s: String) = bufferFactory.wrap(s.toByteArray(charset))
        fun line(v: Any): String = try {
            dev.novafile.nova.NovaLines.recordText(codec.mapper.toValue(v, element.takeIf { it.rawClass.isInstance(v) }))
        } catch (e: RuntimeException) {
            throw EncodingException("Could not write NOVA Lines: ${e.message}", e)
        }
        // A Mono (a collection return value) is written as one buffer: Spring expects exactly one for a Mono.
        if (input is Mono) {
            return Mono.from(input).map { v ->
                val items = (v as? Iterable<*>)?.filterNotNull() ?: (v as? Array<*>)?.filterNotNull() ?: listOf(v)
                val sb = StringBuilder(dev.novafile.nova.NovaLines.headerText())
                items.forEach { sb.append(line(it)) }
                buffer(sb.append("@end ").append(items.size).append('\n').toString())
            }.flux()
        }
        // A Flux streams: one buffer per record, flushed as each is emitted, then the count.
        val count = java.util.concurrent.atomic.AtomicLong()
        return Flux.concat(
            Mono.fromCallable { buffer(dev.novafile.nova.NovaLines.headerText()) },
            Flux.from(input).map { v -> buffer(line(v)).also { count.incrementAndGet() } },
            Mono.fromCallable { buffer("@end ${count.get()}\n") },
        )
    }
}
