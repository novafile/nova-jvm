package dev.novafile.nova.spring

import dev.novafile.nova.NovaException
import dev.novafile.nova.Profile
import dev.novafile.nova.jackson.NovaMapper
import dev.novafile.nova.schema.Issue
import dev.novafile.nova.schema.SchemaViolationException
import org.springframework.core.GenericTypeResolver
import org.springframework.http.HttpInputMessage
import org.springframework.http.HttpOutputMessage
import org.springframework.http.MediaType
import org.springframework.http.converter.AbstractGenericHttpMessageConverter
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.http.converter.HttpMessageNotWritableException
import org.springframework.web.server.PayloadTooLargeException
import tools.jackson.core.JacksonException
import tools.jackson.databind.JavaType
import java.lang.reflect.Type
import java.nio.charset.Charset

/**
 * A NOVA body that does not satisfy the schema its target class declares. Spring MVC answers it with 400 and a
 * problem detail that lists every issue with its path (see [NovaSchemaViolationAdvice]).
 */
class NovaSchemaViolationException(val issues: List<Issue>, input: HttpInputMessage, cause: Throwable? = null) :
    HttpMessageNotReadableException("NOVA does not satisfy its schema:\n" + issues.joinToString("\n"), cause, input)

/**
 * Shared binding for both converters: resolves generic types, bounds the body size and maps failures to
 * Spring's exceptions. A body longer than the codec's limit is refused with [PayloadTooLargeException]
 * (HTTP 413 in Spring MVC) before it is parsed.
 */
abstract class AbstractNovaHttpMessageConverter(protected val codec: NovaBodyCodec, vararg types: MediaType) :
    AbstractGenericHttpMessageConverter<Any>(*types) {

    override fun supports(clazz: Class<*>) = true

    override fun readInternal(clazz: Class<out Any>, input: HttpInputMessage): Any = read(clazz, null, input)

    override fun read(type: Type, contextClass: Class<*>?, input: HttpInputMessage): Any {
        val javaType = codec.mapper.constructType(GenericTypeResolver.resolveType(type, contextClass))
        // One byte past the limit tells a body that is too long from one that fits exactly.
        val body = input.body.readNBytes(codec.maxBodySize.toInt() + 1)
        if (body.size > codec.maxBodySize) {
            throw PayloadTooLargeException(IllegalStateException("NOVA body exceeds ${codec.maxBodySize} bytes"))
        }
        return try {
            decode(body, input.headers.contentType?.charset ?: Charsets.UTF_8, javaType)
        } catch (e: NovaException) {
            throw HttpMessageNotReadableException("Invalid NOVA: ${e.message}", e, input)
        } catch (e: SchemaViolationException) {
            throw NovaSchemaViolationException(e.issues, input, e)
        } catch (e: JacksonException) {
            throw HttpMessageNotReadableException("NOVA does not match ${javaType.typeName}: ${e.originalMessage}", e, input)
        }
    }

    override fun writeInternal(value: Any, type: Type?, output: HttpOutputMessage) {
        val javaType = type?.let(codec.mapper::constructType)?.takeIf { it.rawClass.isInstance(value) }
        val bytes = try {
            encode(value, javaType, output.headers.contentType?.charset ?: Charsets.UTF_8)
        } catch (e: RuntimeException) {
            throw HttpMessageNotWritableException("Could not write NOVA: ${e.message}", e)
        }
        output.body.write(bytes)
    }

    protected abstract fun decode(body: ByteArray, charset: Charset, type: JavaType): Any
    protected abstract fun encode(value: Any, type: JavaType?, charset: Charset): ByteArray
}

/** Reads and writes NOVA text as `application/nova` and `application/…+nova` vendor types. */
class NovaHttpMessageConverter(codec: NovaBodyCodec) :
    AbstractNovaHttpMessageConverter(codec, NovaMediaTypes.TEXT, NovaMediaTypes.TEXT_SUFFIXED) {

    @JvmOverloads
    constructor(mapper: NovaMapper, profile: Profile = Profile.HUMAN, maxBodySize: Long = DEFAULT_MAX_BODY_SIZE) :
        this(NovaBodyCodec(mapper, profile, maxBodySize))

    override fun decode(body: ByteArray, charset: Charset, type: JavaType): Any = codec.readText(body, charset, type)
    override fun encode(value: Any, type: JavaType?, charset: Charset): ByteArray = codec.writeText(value, type, charset)
}

/** Reads and writes NOVA binary frames as `application/vnd.nova+binary`; frames are written compact with a CRC-32. */
class NovaFrameHttpMessageConverter(codec: NovaBodyCodec) : AbstractNovaHttpMessageConverter(codec, NovaMediaTypes.FRAME) {
    @JvmOverloads
    constructor(mapper: NovaMapper, maxBodySize: Long = DEFAULT_MAX_BODY_SIZE) : this(NovaBodyCodec(mapper, Profile.HUMAN, maxBodySize))

    override fun decode(body: ByteArray, charset: Charset, type: JavaType): Any = codec.readFrame(body, type)
    override fun encode(value: Any, type: JavaType?, charset: Charset): ByteArray = codec.writeFrame(value, type)
}

/**
 * Reads and writes collections and arrays as NOVA Lines (`application/nova-lines`): one record per line, for
 * exports and LLM pipelines. Other types are left to the other converters.
 */
class NovaLinesHttpMessageConverter(codec: NovaBodyCodec) : AbstractNovaHttpMessageConverter(codec, NovaMediaTypes.LINES) {
    override fun supports(clazz: Class<*>) = Collection::class.java.isAssignableFrom(clazz) || clazz.isArray

    private fun listLike(type: Type, contextClass: Class<*>?) =
        codec.mapper.constructType(GenericTypeResolver.resolveType(type, contextClass)).let { it.isCollectionLikeType || it.isArrayType }

    override fun canRead(type: Type, contextClass: Class<*>?, mediaType: MediaType?) = listLike(type, contextClass) && canRead(mediaType)
    override fun canWrite(type: Type?, clazz: Class<*>, mediaType: MediaType?) = (type?.let { listLike(it, null) } ?: supports(clazz)) && canWrite(mediaType)

    override fun decode(body: ByteArray, charset: Charset, type: JavaType): Any = codec.readLines(body, charset, type)
    override fun encode(value: Any, type: JavaType?, charset: Charset): ByteArray = codec.writeLines(value, type, charset)
}
