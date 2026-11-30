package dev.novafile.nova.spring

import dev.novafile.nova.Directive
import dev.novafile.nova.NovaBinary
import dev.novafile.nova.NovaDocument
import dev.novafile.nova.ListValue
import dev.novafile.nova.NovaException
import dev.novafile.nova.NovaLines
import dev.novafile.nova.Value
import dev.novafile.nova.NovaText
import dev.novafile.nova.Profile
import dev.novafile.nova.jackson.NovaMapper
import dev.novafile.nova.NovaPath
import dev.novafile.nova.Segment
import dev.novafile.nova.schema.ClasspathSchemas
import dev.novafile.nova.schema.Issue
import dev.novafile.nova.schema.SchemaViolationException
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

    /** NOVA Lines, one record per line (proposal 0002 §4.2). */
    @JvmField val LINES: MediaType = MediaType("application", "nova-lines", Charsets.UTF_8)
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

    /**
     * A NOVA Lines body as a collection or array [type]. Malformed lines fail the whole body (strict); a
     * [dev.novafile.nova.schema.NovaSchema] on the element class is applied to every record.
     */
    fun readLines(body: ByteArray, charset: Charset, type: JavaType): Any {
        val records = NovaLines.readStrict(strictDecode(body, charset)).records
        val element = type.contentType ?: throw IllegalArgumentException("NOVA Lines reads into collections and arrays, not ${type.typeName}")
        return mapper.fromValue(ListValue(records.mapIndexed { i, r -> record(r, element, i.toLong()) }), type)
    }

    /** One NOVA Lines record, resolved against the schema [element] declares, if any; issues are reported under `[index]`. */
    fun record(record: Value, element: JavaType, index: Long): Value = try {
        ClasspathSchemas.of(element.rawClass)?.let { (schema, def) -> schema.resolve(record, def) } ?: record
    } catch (e: SchemaViolationException) {
        throw SchemaViolationException(e.issues.map { Issue(NovaPath(listOf(Segment.Index(index)) + it.path.segments), it.message) })
    }

    /** A collection or array as a NOVA Lines body: header, one line per element, `@end`. */
    fun writeLines(value: Any?, type: JavaType?, charset: Charset): ByteArray {
        val list = mapper.toValue(value, type) as? ListValue ?: throw IllegalArgumentException("NOVA Lines writes collections and arrays")
        return NovaLines.write(list.items).toByteArray(charset)
    }

    fun writeText(value: Any?, type: JavaType?, charset: Charset): ByteArray = mapper.writeValueAsString(value, profile, type).toByteArray(charset)

    fun writeFrame(value: Any?, type: JavaType?): ByteArray = mapper.writeValueAsFrame(value, type = type)

    /**
     * Resolve against the schema the target declares: on the class itself, or, for a collection or array, on its
     * element class, record by record with index paths.
     */
    private fun bind(doc: NovaDocument, type: JavaType): Any {
        val declared = ClasspathSchemas.of(type.rawClass)
        val element = type.contentType?.takeIf { (type.isCollectionLikeType || type.isArrayType) && ClasspathSchemas.of(it.rawClass) != null }
        val value = when {
            declared != null -> declared.let { (schema, def) -> schema.resolve(doc, def) }
            element != null && doc.value is ListValue -> ListValue((doc.value as ListValue).items.mapIndexed { i, r -> record(r, element, i.toLong()) })
            else -> doc.value
        }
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
