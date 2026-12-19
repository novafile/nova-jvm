package dev.novafile.nova.seal

import dev.novafile.nova.MapValue
import dev.novafile.nova.NovaException
import dev.novafile.nova.NovaPath
import dev.novafile.nova.NovaText
import dev.novafile.nova.RecordValue
import dev.novafile.nova.Segment
import dev.novafile.nova.StringValue
import dev.novafile.nova.Value
import dev.novafile.nova.schema.Schema
import dev.novafile.nova.schema.TypeKind

/**
 * A sealed document as tools edit it: its text, its stored value and its wrapped data keys. Changing a value keeps the
 * ciphertext of every other one, so a diff shows only what changed.
 */
class Document private constructor(val src: String, val value: Value, val stanzas: List<Stanza>) {
    /** Whether the document has `@seal` lines. */
    val isSealed: Boolean get() = stanzas.isNotEmpty()

    /** The data key, unwrapped by one of [identities]. Throws [SealException]. */
    fun key(identities: List<Identity>): DataKey = Seal.unwrapKey(stanzas, identities)

    /**
     * The document's data key and `@seal` lines; for a document without any, a new key wrapped for [recipients].
     * Throws [SealException.KeyLost] if the document holds sealed values but no `@seal` line.
     */
    fun keyOrNew(identities: List<Identity>, recipients: List<Recipient>): Pair<DataKey, List<Stanza>> {
        if (isSealed) return key(identities) to stanzas
        if (value.containsSealed()) throw SealException.KeyLost()
        if (recipients.isEmpty()) throw SealException.Provider("a new data key needs a recipient")
        val key = DataKey.generate()
        return key to Seal.wrapKey(key, recipients)
    }

    /** The stored value with its sealed values opened, clear values kept. */
    fun clear(schema: Schema, key: DataKey): Value = clearWith(schema, key, emptyList())

    /** As [clear], opening write-only values with [identities]. */
    fun clearWith(schema: Schema, key: DataKey, identities: List<Identity>): Value = Seal.unsealAllowingClearWith(value, schema, key, identities)

    /** [clear] sealed again, keeping the ciphertext of every value that did not change. */
    fun reseal(schema: Schema, clear: Value, key: DataKey): Value {
        schema.validate(clear).takeIf { it.isNotEmpty() }?.let { throw SealException.Invalid(it) }
        return Seal.reseal(value, clear, schema, key, Seal.sealsPersonal(value, schema))
    }

    /**
     * The stored value with [new] at [path], sealed. Throws [SealException.Unclassified] if the schema does not classify
     * [path], so the value would be stored in clear, and [SealException.NoPlace] if [path] reaches no place.
     */
    fun set(schema: Schema, key: DataKey, path: NovaPath, new: Value): Value = setWith(schema, key, emptyList(), path, new)

    /** As [set], opening write-only values with [identities] first. */
    fun setWith(schema: Schema, key: DataKey, identities: List<Identity>, path: NovaPath, new: Value): Value {
        val sealed = reseal(schema, setAt(clearWith(schema, key, identities), path, new), key)
        // Sealed, or inside a sealed value, where the path no longer reaches.
        if (path.find(sealed)?.let { it.asSealed() == null } == true) throw SealException.Unclassified(path.toString())
        return sealed
    }

    /**
     * The stored value with [new] at [path], sealed for [recipients] without the data key (suite 3, proposal 0012.4.4):
     * for writers that may replace a secret but not read the others. Only [new] is checked against its type. Throws
     * [SealException.NoPlace], [SealException.Unclassified] if the document would not seal a value there, and
     * [SealException.Invalid] if [new] does not fit.
     */
    fun setWriteOnly(schema: Schema, path: NovaPath, new: Value, recipients: List<Recipient>): Value {
        val placed = setAt(value, path, new)
        // Validation checks the clear value at its place; sealed values elsewhere pass.
        schema.validate(placed).takeIf { it.isNotEmpty() }?.let { throw SealException.Invalid(it) }
        val target = path.find(placed)
        // The same place, however the path names it (`[1]` or `[id=web]`).
        val place = Seal.sealingPlaces(placed, schema, Seal.sealsPersonal(value, schema)).firstOrNull { it.path.find(placed) === target && target != null }
            ?: throw SealException.Unclassified(path.toString())
        return Seal.replaceAt(placed, place.path) { Seal.sealValueWriteOnly(it, schema, place.stable, recipients) }
    }

    /** [root] with [new] at [path]: records and maps gain an entry; elsewhere the place must exist. */
    private fun setAt(root: Value, path: NovaPath, new: Value): Value {
        val parent = NovaPath(path.segments.dropLast(1))
        val last = path.segments.lastOrNull() ?: throw SealException.NoPlace(path.toString())
        val target = parent.find(root)
        return when {
            target is RecordValue && last is Segment.Field -> Seal.replaceAt(root, parent) { RecordValue(LinkedHashMap(target.fields).apply { put(last.name, new) }) }
            target is MapValue && (last is Segment.Key || last is Segment.Field) -> {
                val k = if (last is Segment.Key) last.value else StringValue((last as Segment.Field).name)
                Seal.replaceAt(root, parent) { MapValue(target.entries.filter { it.first != k } + (k to new)) }
            }
            else -> Seal.replaceAt(root, path) { new }
        }
    }

    /**
     * The document text with [value] as its body and [stanzas] as its `@seal` lines, in the layout of [layout] (or of
     * this document): its header is kept, and where only values changed (sealing, replacing a value) so are the body's
     * comments and layout ([NovaText.rewrite]). Otherwise the body is written anew in the human profile.
     */
    @JvmOverloads
    fun render(value: Value, stanzas: List<Stanza>, layout: String? = null): String {
        val base = layout ?: src
        val kept = try {
            NovaText.rewrite(base, value)
        } catch (_: NovaException) {
            null
        }
        kept?.let { return Seal.withSealLines(it, stanzas) }
        val header = Seal.withSealLines(base, stanzas)
        val lines = Regex("(?<=\n)").split(header).filter { it.isNotEmpty() }
        val head = lines.takeWhile { it.trimEnd().isEmpty() || it.startsWith("#") || it.startsWith("@") }.joinToString("")
        return head + NovaText.write(value)
    }

    companion object {
        /** Parse a document. Throws [SealException.Format]. */
        @JvmStatic
        fun parse(src: String): Document {
            val doc = try {
                NovaText.parseDocument(src)
            } catch (e: NovaException) {
                throw SealException.Format(e.message ?: "malformed document")
            }
            return Document(src, doc.value, Seal.stanzas(doc.directives))
        }

        /**
         * The value typed text [raw] stands for at [path], as a person enters a secret: text for string-like types,
         * else the flow value it reads as. Text that reads as a string (or not at all) stays as typed: parsing would
         * drop a `#…` "comment" or quotes from a secret. Resolution checks the type afterwards.
         */
        @JvmStatic
        fun inputValue(schema: Schema, path: NovaPath, raw: String): Value {
            val stringy = schema.typeAt(path)?.let { schema.deref(it).first.kind }.let {
                it == TypeKind.StringType || it == TypeKind.BytesType || it == TypeKind.TimestampType || it == TypeKind.DurationType || it is TypeKind.LiteralType
            }
            if (stringy) return StringValue(raw)
            val parsed = try {
                NovaText.parseFlowPrefix(raw).takeIf { (_, end) -> raw.substring(end).isBlank() }?.first
            } catch (_: NovaException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
            return parsed?.takeIf { it !is StringValue } ?: StringValue(raw)
        }
    }
}
