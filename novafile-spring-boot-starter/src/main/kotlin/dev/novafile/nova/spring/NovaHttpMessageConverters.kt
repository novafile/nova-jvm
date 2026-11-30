package dev.novafile.nova.spring

import dev.novafile.nova.NovaBinary
import dev.novafile.nova.NovaException
import dev.novafile.nova.NovaText
import dev.novafile.nova.Profile
import dev.novafile.nova.jackson.NovaMapper
import org.springframework.core.GenericTypeResolver
import org.springframework.http.HttpInputMessage
import org.springframework.http.HttpOutputMessage
import org.springframework.http.MediaType
import org.springframework.http.converter.AbstractGenericHttpMessageConverter
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.http.converter.HttpMessageNotWritableException
import org.springframework.web.server.PayloadTooLargeException
import tools.jackson.core.JacksonException
import java.lang.reflect.Type
import java.nio.charset.Charset

/** Media types of the NOVA representations. */
object NovaMediaTypes {
    /** NOVA text (§4). The spec does not register a media type; this is the one these converters use. */
    @JvmField val TEXT: MediaType = MediaType("application", "nova", Charsets.UTF_8)

    /** Any `application/…+nova` vendor type, read and written as NOVA text. */
    @JvmField val TEXT_SUFFIXED: MediaType = MediaType("application", "*+nova", Charsets.UTF_8)

    /** A NOVA binary frame (§5.4). */
    @JvmField val FRAME: MediaType = MediaType("application", "vnd.nova+binary")
}

/** The default body size limit of the NOVA converters: 10 MiB. */
const val DEFAULT_MAX_BODY_SIZE: Long = 10L * 1024 * 1024

/**
 * Shared binding for both converters: resolves generic types, bounds the body size and maps failures to
 * Spring's exceptions. A body longer than [maxBodySize] bytes is refused with [PayloadTooLargeException]
 * (HTTP 413 in Spring MVC) before it is parsed.
 */
abstract class AbstractNovaHttpMessageConverter(
    protected val mapper: NovaMapper,
    protected val maxBodySize: Long,
    vararg types: MediaType,
) : AbstractGenericHttpMessageConverter<Any>(*types) {

    init {
        require(maxBodySize in 0 until Int.MAX_VALUE) { "maxBodySize must be between 0 and ${Int.MAX_VALUE - 1} bytes" }
    }

    override fun supports(clazz: Class<*>) = true

    override fun readInternal(clazz: Class<out Any>, input: HttpInputMessage): Any = read(clazz, null, input)

    override fun read(type: Type, contextClass: Class<*>?, input: HttpInputMessage): Any {
        val javaType = mapper.constructType(GenericTypeResolver.resolveType(type, contextClass))
        // One byte past the limit tells a body that is too long from one that fits exactly.
        val body = input.body.readNBytes(maxBodySize.toInt() + 1)
        if (body.size > maxBodySize) {
            throw PayloadTooLargeException(IllegalStateException("NOVA body exceeds $maxBodySize bytes"))
        }
        return try {
            decode(body, input.headers.contentType?.charset ?: Charsets.UTF_8, javaType)
        } catch (e: NovaException) {
            throw HttpMessageNotReadableException("Invalid NOVA: ${e.message}", e, input)
        } catch (e: JacksonException) {
            throw HttpMessageNotReadableException("NOVA does not match ${javaType.typeName}: ${e.originalMessage}", e, input)
        }
    }

    override fun writeInternal(value: Any, type: Type?, output: HttpOutputMessage) {
        val javaType = type?.let(mapper::constructType)?.takeIf { it.rawClass.isInstance(value) }
        val bytes = try {
            encode(value, javaType, output.headers.contentType?.charset ?: Charsets.UTF_8)
        } catch (e: RuntimeException) {
            throw HttpMessageNotWritableException("Could not write NOVA: ${e.message}", e)
        }
        output.body.write(bytes)
    }

    protected abstract fun decode(body: ByteArray, charset: Charset, type: tools.jackson.databind.JavaType): Any
    protected abstract fun encode(value: Any, type: tools.jackson.databind.JavaType?, charset: Charset): ByteArray
}

/** Reads and writes NOVA text as `application/nova` and `application/…+nova` vendor types. */
class NovaHttpMessageConverter @JvmOverloads constructor(
    mapper: NovaMapper,
    private val profile: Profile = Profile.HUMAN,
    maxBodySize: Long = DEFAULT_MAX_BODY_SIZE,
) : AbstractNovaHttpMessageConverter(mapper, maxBodySize, NovaMediaTypes.TEXT, NovaMediaTypes.TEXT_SUFFIXED) {

    override fun decode(body: ByteArray, charset: Charset, type: tools.jackson.databind.JavaType): Any =
        mapper.fromValue(NovaText.parse(strictDecode(body, charset)), type)

    /** Malformed bytes are an error, not replacement characters. */
    private fun strictDecode(body: ByteArray, charset: Charset): String = try {
        charset.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(body)).toString()
    } catch (e: java.nio.charset.CharacterCodingException) {
        throw NovaException("request body is not valid ${charset.name()}")
    }

    override fun encode(value: Any, type: tools.jackson.databind.JavaType?, charset: Charset): ByteArray =
        mapper.writeValueAsString(value, profile, type).toByteArray(charset)
}

/** Reads and writes NOVA binary frames as `application/vnd.nova+binary`; frames are written compact with a CRC-32. */
class NovaFrameHttpMessageConverter @JvmOverloads constructor(mapper: NovaMapper, maxBodySize: Long = DEFAULT_MAX_BODY_SIZE) :
    AbstractNovaHttpMessageConverter(mapper, maxBodySize, NovaMediaTypes.FRAME) {
    override fun decode(body: ByteArray, charset: Charset, type: tools.jackson.databind.JavaType): Any =
        mapper.fromValue(NovaBinary.readFrame(body).value, type)

    override fun encode(value: Any, type: tools.jackson.databind.JavaType?, charset: Charset): ByteArray =
        mapper.writeValueAsFrame(value, type = type)
}
