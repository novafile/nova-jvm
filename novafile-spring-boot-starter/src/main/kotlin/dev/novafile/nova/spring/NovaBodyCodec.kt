package dev.novafile.nova.spring

import dev.novafile.nova.Directive
import dev.novafile.nova.NovaBinary
import dev.novafile.nova.NovaDocument
import dev.novafile.nova.NovaException
import dev.novafile.nova.NovaText
import dev.novafile.nova.Profile
import dev.novafile.nova.jackson.NovaMapper
import dev.novafile.nova.schema.ClasspathSchemas
import org.springframework.http.MediaType
import tools.jackson.databind.JavaType
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** Media types of the NOVA representations. */
object NovaMediaTypes {
    /** NOVA text (§4). The spec does not register a media type; this is the one these converters use. */
    @JvmField val TEXT: MediaType = MediaType("application", "nova", Charsets.UTF_8)

    /** Any `application/…+nova` vendor type, read and written as NOVA text. */
    @JvmField val TEXT_SUFFIXED: MediaType = MediaType("application", "*+nova", Charsets.UTF_8)

    /** A NOVA binary frame (§5.4). */
    @JvmField val FRAME: MediaType = MediaType("application", "vnd.nova+binary")
}

/** The default body size limit of the NOVA converters and codecs: 10 MiB. */
const val DEFAULT_MAX_BODY_SIZE: Long = 10L * 1024 * 1024

/**
 * Turns NOVA bodies into objects and back, for both the Spring MVC converters and the WebFlux codecs.
 *
 * Reading parses the body, then, if the target class carries [dev.novafile.nova.schema.NovaSchema], checks the
 * document's `@schema` reference and resolves it against that schema, and finally binds it with [mapper].
 * Failures surface as [NovaException] (malformed input), [dev.novafile.nova.schema.SchemaViolationException]
 * (schema issues) or Jackson's exceptions (binding); callers map them to their framework's errors.
 */
class NovaBodyCodec @JvmOverloads constructor(
    val mapper: NovaMapper,
    val profile: Profile = Profile.HUMAN,
    val maxBodySize: Long = DEFAULT_MAX_BODY_SIZE,
) {
    init {
        require(maxBodySize in 0 until Int.MAX_VALUE) { "maxBodySize must be between 0 and ${Int.MAX_VALUE - 1} bytes" }
    }

    fun readText(body: ByteArray, charset: Charset, type: JavaType): Any = bind(NovaText.parseDocument(strictDecode(body, charset)), type)

    fun readFrame(body: ByteArray, type: JavaType): Any {
        val frame = NovaBinary.readFrame(body)
        return bind(NovaDocument(listOfNotNull(frame.schema?.let { Directive("schema", it) }), frame.value), type)
    }

    fun writeText(value: Any?, type: JavaType?, charset: Charset): ByteArray = mapper.writeValueAsString(value, profile, type).toByteArray(charset)

    fun writeFrame(value: Any?, type: JavaType?): ByteArray = mapper.writeValueAsFrame(value, type = type)

    private fun bind(doc: NovaDocument, type: JavaType): Any {
        val declared = ClasspathSchemas.of(type.rawClass)
        val value = declared?.let { (schema, def) -> schema.resolve(doc, def) } ?: doc.value
        return mapper.fromValue(value, type)
    }

    /** Malformed bytes are an error, not replacement characters. */
    private fun strictDecode(body: ByteArray, charset: Charset): String = try {
        charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(body)).toString()
    } catch (e: CharacterCodingException) {
        throw NovaException("body is not valid ${charset.name()}")
    }
}
