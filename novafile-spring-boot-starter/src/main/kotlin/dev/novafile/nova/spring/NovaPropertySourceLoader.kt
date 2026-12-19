package dev.novafile.nova.spring

import dev.novafile.nova.BoolValue
import dev.novafile.nova.BytesValue
import dev.novafile.nova.DurationValue
import dev.novafile.nova.FloatValue
import dev.novafile.nova.IntValue
import dev.novafile.nova.ListValue
import dev.novafile.nova.MapValue
import dev.novafile.nova.NovaDocument
import dev.novafile.nova.NovaText
import dev.novafile.nova.NullValue
import dev.novafile.nova.RecordValue
import dev.novafile.nova.SetValue
import dev.novafile.nova.StringValue
import dev.novafile.nova.TimestampValue
import dev.novafile.nova.TupleValue
import dev.novafile.nova.Value
import dev.novafile.nova.VariantValue
import dev.novafile.nova.schema.Schema
import org.springframework.boot.env.OriginTrackedMapPropertySource
import org.springframework.boot.env.PropertySourceLoader
import org.springframework.core.io.Resource
import org.springframework.util.ClassUtils
import java.util.Base64

/**
 * Loads `application.nova` (and `application-PROFILE.nova`) as Spring configuration, like `application.yaml`.
 *
 * A document is checked against the schema next to it, `application.novs` (or `application-PROFILE.novs`), which also
 * fills in its defaults. Sealed values (proposal 0012) and `@file`/`@env` references (proposal 0013) are opened before
 * Spring binds anything, with the keys and sources the process environment names ([dev.novafile.nova.seal.Sources.fromEnvironment]):
 * `NOVA_IDENTITY` or `NOVA_PASSPHRASE` for sealed values, `NOVA_SECRETS_DIR` for `@file`. That needs `novafile-seal`
 * on the classpath, and the schema, which says what is classified.
 *
 * Records become dotted property names, lists indexes (`servers[0].host`), unit variants their tag (for enums),
 * durations ISO-8601 text and bytes base64.
 */
class NovaPropertySourceLoader internal constructor(private val env: Map<String, String>?) : PropertySourceLoader {
    /** The loader Spring instantiates; it reads the process environment. */
    constructor() : this(null)

    override fun getFileExtensions(): Array<String> = arrayOf("nova")

    override fun load(name: String, resource: Resource): List<org.springframework.core.env.PropertySource<*>> {
        val text = resource.inputStream.use { String(it.readAllBytes(), Charsets.UTF_8) }
        val doc = NovaText.parseDocument(text)
        val schema = schemaFor(resource)?.let { Schema.parse(it.inputStream.use { s -> String(s.readAllBytes(), Charsets.UTF_8) }) }
        val value = open(doc, schema, resource.description)
        val props = LinkedHashMap<String, Any>()
        flatten("", value, props)
        if (props.isEmpty()) return emptyList()
        return listOf(OriginTrackedMapPropertySource(name, props, true))
    }

    /** The document's value, resolved against [schema] if there is one, with sealed values and references opened. */
    private fun open(doc: NovaDocument, schema: Schema?, what: String): Value {
        val sealed = doc.value.containsSealed() || doc.directives.any { it.name == "seal" }
        if (!sealed && !doc.value.containsReferences()) return schema?.resolve(doc) ?: doc.value
        requireNotNull(schema) { "$what holds sealed values or @file/@env references: put its schema next to it (.novs), which says what is classified" }
        check(ClassUtils.isPresent(SOURCES, javaClass.classLoader)) {
            "$what holds sealed values or @file/@env references: add the dependency dev.novafile:novafile-seal to open them"
        }
        return Opener.open(doc, schema, env ?: System.getenv())
    }

    /** `NAME.novs` next to `NAME.nova`, else `BASE.novs` for a profile document `BASE-PROFILE.nova`. */
    private fun schemaFor(resource: Resource): Resource? {
        val file = resource.filename ?: return null
        val base = file.removeSuffix(".nova")
        return listOfNotNull("$base.novs", base.substringBefore('-', "").takeIf { it.isNotEmpty() }?.let { "$it.novs" })
            .asSequence()
            .map { runCatching { resource.createRelative(it) }.getOrNull() }
            .firstOrNull { it != null && it.exists() }
    }

    /** Kept apart so that `novafile-seal` is loaded only for documents that need it. */
    private object Opener {
        fun open(doc: NovaDocument, schema: Schema, env: Map<String, String>): Value {
            val opened = dev.novafile.nova.seal.Sources.fromEnvironment(env).open(doc.directives, doc.value, schema)
            return schema.resolve(NovaDocument(doc.directives, opened))
        }
    }

    private companion object {
        const val SOURCES = "dev.novafile.nova.seal.Sources"

        /** [v] as Spring properties under [prefix]. */
        fun flatten(prefix: String, v: Value, out: MutableMap<String, Any>) {
            fun child(name: String) = if (prefix.isEmpty()) name else "$prefix.$name"
            when (v) {
                is RecordValue -> v.fields.forEach { (k, x) -> flatten(child(k), x, out) }
                is MapValue -> v.entries.forEach { (k, x) ->
                    val key = (k as? StringValue)?.value
                    flatten(if (key != null && key.all { it.isLetterOrDigit() || it == '-' || it == '_' }) child(key) else "$prefix[${scalar(k)}]", x, out)
                }
                is ListValue -> indexed(prefix, v.items, out)
                is TupleValue -> indexed(prefix, v.items, out)
                is SetValue -> indexed(prefix, v.items, out)
                is VariantValue -> if (v.payload == null) out[prefix] = v.tag else flatten(child(v.tag), v.payload!!, out)
                else -> out[prefix] = scalar(v)
            }
        }

        fun indexed(prefix: String, items: List<Value>, out: MutableMap<String, Any>) {
            if (items.isEmpty()) out[prefix] = ""
            items.forEachIndexed { i, x -> flatten("$prefix[$i]", x, out) }
        }

        /** A scalar as the value Spring converts from. */
        fun scalar(v: Value): Any = when (v) {
            is NullValue -> ""
            is BoolValue -> v.value
            is IntValue -> v.value
            is FloatValue -> v.value
            is StringValue -> v.value
            is BytesValue -> Base64.getEncoder().encodeToString(v.value)
            is TimestampValue -> v.value.toString()
            is DurationValue -> v.value.toString()
            else -> NovaText.flow(v)
        }
    }
}
