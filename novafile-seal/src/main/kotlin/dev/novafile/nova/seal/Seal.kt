package dev.novafile.nova.seal

import dev.novafile.nova.Directive
import dev.novafile.nova.ListValue
import dev.novafile.nova.MapValue
import dev.novafile.nova.NovaBinary
import dev.novafile.nova.NovaException
import dev.novafile.nova.NovaPath
import dev.novafile.nova.NullValue
import dev.novafile.nova.RecordValue
import dev.novafile.nova.Segment
import dev.novafile.nova.SetValue
import dev.novafile.nova.StringValue
import dev.novafile.nova.TupleValue
import dev.novafile.nova.Value
import dev.novafile.nova.VariantValue
import dev.novafile.nova.schema.Classification
import dev.novafile.nova.schema.Schema
import dev.novafile.nova.schema.SchemaViolationException
import dev.novafile.nova.schema.StablePlace

/**
 * Sealed values (proposal 0012): classified values encrypted in place with XChaCha20-Poly1305 under one data key per
 * document, bound to the schema name and the value's stable path. The data key is wrapped once per recipient in
 * `@seal` lines ([Stanza]); the functions here take the unwrapped key, so any key provider fits.
 *
 * Payloads start with a cipher suite byte: 1 (unpadded, read only), 2 (the data key's id and padding to 32 bytes,
 * written by default) and 3 (write-only: under a value key wrapped for age recipients, opened with an [Identity]).
 */
object Seal {
    /** The directive that carries a wrapped data key. */
    const val DIRECTIVE = "seal"

    /** The cipher suite byte of unpadded XChaCha20-Poly1305 payloads without key id, read only. */
    const val SUITE_XCHACHA20_POLY1305: Byte = 1

    /** The cipher suite byte of XChaCha20-Poly1305 payloads with the data key's id and padding, written by default. */
    const val SUITE_KEYED_PADDED: Byte = 2

    /** The cipher suite byte of write-only payloads: a value key wrapped for age recipients (proposal 0012.4.4). */
    const val SUITE_WRITE_ONLY: Byte = 3

    /** Length of the data key id in suite 2 payloads. */
    const val KEY_ID_LEN = 12

    /** Plaintexts are padded to a multiple of this many bytes. */
    private const val PAD = 32
    private const val MAX_PASSPHRASE_TRIES = 2

    /** The wrapped data keys in [directives]. Throws [SealException.Format]. */
    @JvmStatic
    fun stanzas(directives: List<Directive>): List<Stanza> = directives.filter { it.name == DIRECTIVE }.map { Stanza.parse(it.argument) }

    /** [key] wrapped for each of [recipients]. */
    @JvmStatic
    fun wrapKey(key: DataKey, recipients: List<Recipient>): List<Stanza> = recipients.map { it.wrap(key) }

    /** The data key from the first of [stanzas] one of [identities] unwraps. Throws [SealException]. */
    @JvmStatic
    fun unwrapKey(stanzas: List<Stanza>, identities: List<Identity>): DataKey = unwrapKeyAt(stanzas, identities).first

    /**
     * As [unwrapKey], with the index of the stanza that held the key. Only the first two `argon2id` stanzas are tried:
     * each costs a key derivation, so a header full of them cannot stall the reader. Throws the first provider error if
     * nothing unwraps, else [SealException.NoKey].
     */
    @JvmStatic
    fun unwrapKeyAt(stanzas: List<Stanza>, identities: List<Identity>): Pair<DataKey, Int> {
        var firstError: SealException? = null
        var passphraseTries = 0
        stanzas.forEachIndexed { n, s ->
            if (s.kind == PassphraseKey.KIND && ++passphraseTries > MAX_PASSPHRASE_TRIES) return@forEachIndexed
            for (i in identities) {
                try {
                    i.unwrap(s)?.let { return it to n }
                } catch (e: SealException) {
                    if (firstError == null) firstError = e
                }
            }
        }
        throw firstError ?: SealException.NoKey()
    }

    private fun marks(v: Value, schema: Schema): List<StablePlace> = try {
        schema.classifyStable(v)
    } catch (e: SchemaViolationException) {
        throw SealException.Invalid(e.issues)
    }

    /** The outermost places sealing seals: `@secret` values, and `@personal` ones with [personal]. */
    private fun places(v: Value, schema: Schema, personal: Boolean): List<StablePlace> {
        val marks = marks(v, schema).filter { personal || it.classification == Classification.SECRET }
        fun inner(p: NovaPath) = marks.any { q -> q.path.segments.size < p.segments.size && p.segments.subList(0, q.path.segments.size) == q.path.segments }
        return marks.filterNot { inner(it.path) }
    }

    /** Whether [v] is a value in clear: not sealed, not a reference and not null. */
    @JvmStatic
    /** The places of [v] sealing seals, with their stable paths. */
    internal fun sealingPlaces(v: Value, schema: Schema, personal: Boolean): List<StablePlace> = places(v, schema, personal)

    fun isClear(v: Value): Boolean = v.asSealed() == null && v.asReference() == null && v != NullValue

    /** The places of [v] sealing would seal that hold a value in clear. */
    @JvmStatic
    fun clearPlaces(v: Value, schema: Schema, personal: Boolean): List<NovaPath> =
        places(v, schema, personal).map { it.path }.filter { p -> p.find(v)?.let(::isClear) == true }

    private fun aad(suite: Byte, schema: Schema, at: NovaPath) =
        "nova-sealed/$suite\u0000".toByteArray() + (schema.name ?: "").toByteArray() + byteArrayOf(0) + at.toString().toByteArray()

    /** [plain] padded to a multiple of 32 bytes: `0x80`, then zeros (ISO/IEC 7816-4). */
    private fun pad(plain: ByteArray): ByteArray = plain.copyOf((plain.size + 1 + PAD - 1) / PAD * PAD).also { it[plain.size] = 0x80.toByte() }

    /** [padded] without its padding. Throws [SealException.Format]. */
    private fun unpad(padded: ByteArray): ByteArray {
        var zeros = 0
        while (zeros < padded.size && padded[padded.size - 1 - zeros] == 0.toByte()) zeros++
        val end = padded.size - zeros - 1
        if (end < 0 || zeros >= PAD || padded[end] != 0x80.toByte()) throw SealException.Format("sealed value has malformed padding")
        return padded.copyOf(end)
    }

    /** `nonce ‖ ciphertext` of [plain] under [key]. */
    private fun encrypt(key: ByteArray, plain: ByteArray, aad: ByteArray): ByteArray {
        val nonce = Crypto.random(NONCE_LEN)
        return nonce + Crypto.xchachaSeal(key, nonce, plain, aad)
    }

    /** The plaintext of `nonce ‖ ciphertext` in [data] under [key], or null if it does not decrypt. */
    private fun decrypt(key: ByteArray, data: ByteArray, aad: ByteArray): ByteArray? {
        if (data.size < NONCE_LEN) throw SealException.Format("sealed payload is too short")
        return Crypto.xchachaOpen(key, data.copyOfRange(0, NONCE_LEN), data.copyOfRange(NONCE_LEN, data.size), aad)
    }

    /** The cipher suite of a sealed [payload], if it has one. */
    @JvmStatic
    fun payloadSuite(payload: ByteArray): Byte? = payload.firstOrNull()

    /** The id of the data key a suite 2 [payload] was sealed under (`k:…`), readable without the key. */
    @JvmStatic
    fun payloadKeyId(payload: ByteArray): String? =
        if (payload.size > KEY_ID_LEN && payload[0] == SUITE_KEYED_PADDED) keyIdText(payload.copyOfRange(1, 1 + KEY_ID_LEN)) else null

    /** [value] sealed under [key] for stable path [at], in suite 2: suite byte, key id, nonce, ciphertext of its padded canonical encoding. */
    @JvmStatic
    fun sealValue(value: Value, schema: Schema, at: NovaPath, key: DataKey): Value =
        VariantValue.sealed(byteArrayOf(SUITE_KEYED_PADDED) + key.idBytes() + encrypt(key.raw, pad(NovaBinary.canonical(value)), aad(SUITE_KEYED_PADDED, schema, at)))

    /**
     * [value] sealed for stable path [at] without the data key (suite 3): under a random value key, wrapped in one age file
     * for each of [recipients]. Throws [SealException.Provider] for no recipient, more than 255, or one that is not age.
     */
    @JvmStatic
    fun sealValueWriteOnly(value: Value, schema: Schema, at: NovaPath, recipients: List<Recipient>): Value {
        if (recipients.isEmpty() || recipients.size > 255) throw SealException.Provider("a write-only value needs 1 to 255 age recipients")
        val valueKey = DataKey.generate()
        val out = java.io.ByteArrayOutputStream()
        out.write(SUITE_WRITE_ONLY.toInt())
        out.write(recipients.size)
        for (r in recipients) {
            val st = r.wrap(valueKey)
            if (st.kind != AgeRecipient.KIND) throw SealException.Provider("write-only values are sealed for age recipients, not ${st.kind}")
            out.write(java.nio.ByteBuffer.allocate(4).putInt(st.body.size).array())
            out.write(st.body)
        }
        out.write(encrypt(valueKey.raw, pad(NovaBinary.canonical(value)), aad(SUITE_WRITE_ONLY, schema, at)))
        return VariantValue.sealed(out.toByteArray())
    }

    /** The value in a sealed [payload] at stable path [at]. Throws [SealException]. */
    @JvmStatic
    fun unsealValue(payload: ByteArray, schema: Schema, at: NovaPath, key: DataKey): Value = openValue(payload, schema, at, key, emptyList())

    /**
     * The value in a sealed [payload] at stable path [at]: suites 1 and 2 with the data [key], suite 3 with one of
     * [identities]. Throws [SealException.Decrypt], [SealException.OtherKey], [SealException.WriteOnly],
     * [SealException.NoKey] (no data key for suites 1 and 2) or [SealException.Format].
     */
    @JvmStatic
    fun openValue(payload: ByteArray, schema: Schema, at: NovaPath, key: DataKey?, identities: List<Identity>): Value {
        if (payload.isEmpty()) throw SealException.Format("empty sealed value")
        val suite = payload[0]
        val rest = payload.copyOfRange(1, payload.size)
        fun fail(): Nothing = throw SealException.Decrypt(at.toString())
        val plain = when (suite) {
            SUITE_XCHACHA20_POLY1305 -> decrypt((key ?: throw SealException.NoKey()).raw, rest, aad(suite, schema, at)) ?: fail()
            SUITE_KEYED_PADDED -> {
                val k = key ?: throw SealException.NoKey()
                if (rest.size < KEY_ID_LEN) throw SealException.Format("sealed payload is too short")
                val id = rest.copyOfRange(0, KEY_ID_LEN)
                if (!id.contentEquals(k.idBytes())) throw SealException.OtherKey(at.toString(), keyIdText(id), k.id())
                unpad(decrypt(k.raw, rest.copyOfRange(KEY_ID_LEN, rest.size), aad(suite, schema, at)) ?: fail())
            }
            SUITE_WRITE_ONLY -> {
                val (files, headerLen) = writeOnlyFiles(rest)
                val valueKey = files.firstNotNullOfOrNull { f -> identities.firstNotNullOfOrNull { i -> runCatching { i.unwrap(Stanza(AgeRecipient.KIND, body = f)) }.getOrNull() } }
                    ?: throw SealException.WriteOnly(at.toString())
                unpad(decrypt(valueKey.raw, rest.copyOfRange(headerLen, rest.size), aad(suite, schema, at)) ?: fail())
            }
            else -> throw SealException.Format("unknown cipher suite ${suite.toInt() and 0xFF} of a sealed value")
        }
        return try {
            NovaBinary.decode(plain)
        } catch (e: NovaException) {
            throw SealException.Format("sealed value does not decode: ${e.message}")
        }
    }

    /** The age files of a suite 3 payload (after the suite byte), and the length of the count and files. */
    private fun writeOnlyFiles(rest: ByteArray): Pair<List<ByteArray>, Int> {
        fun short(): Nothing = throw SealException.Format("sealed payload is too short")
        if (rest.isEmpty()) short()
        val files = ArrayList<ByteArray>()
        var at = 1
        repeat(rest[0].toInt() and 0xFF) {
            if (rest.size - at < 4) short()
            val len = java.nio.ByteBuffer.wrap(rest, at, 4).int.toLong() and 0xFFFFFFFFL
            at += 4
            if (rest.size - at < len) short()
            files.add(rest.copyOfRange(at, at + len.toInt()))
            at += len.toInt()
        }
        return files to at
    }

    /** [v] with every clear value in a sealing place sealed under [key]. */
    @JvmStatic
    fun seal(v: Value, schema: Schema, key: DataKey, personal: Boolean): Value {
        var out = v
        for (p in places(v, schema, personal)) {
            // A sealed `null` would count as present for record rules (proposal 0010) until opened.
            out = replaceAt(out, p.path) { if (isClear(it)) sealValue(it, schema, p.stable, key) else it }
        }
        return out
    }

    /**
     * [clear] sealed, keeping the ciphertext of [previous] for every value that did not change, so an edit changes only
     * the lines it touches. Each kept ciphertext is used once: unkeyed elements share a stable path (`[*]`).
     */
    @JvmStatic
    fun reseal(previous: Value, clear: Value, schema: Schema, key: DataKey, personal: Boolean): Value {
        // A write-only value is never kept: a writer with the data key replaces it.
        val old = marks(previous, schema)
            .mapNotNull { m -> m.path.find(previous)?.asSealed()?.takeIf { payloadSuite(it) != SUITE_WRITE_ONLY }?.let { m.stable to it } }
            .toMutableList()
        var out = clear
        for (p in places(clear, schema, personal)) {
            out = replaceAt(out, p.path) { slot ->
                if (!isClear(slot)) return@replaceAt slot
                val kept = old.indexOfFirst { (s, ct) -> s == p.stable && unsealValue(ct, schema, p.stable, key) == slot }
                if (kept >= 0) VariantValue.sealed(old.removeAt(kept).second) else sealValue(slot, schema, p.stable, key)
            }
        }
        return out
    }

    /** Whether [v] seals `@personal` values: it holds one sealed. */
    @JvmStatic
    fun sealsPersonal(v: Value, schema: Schema): Boolean =
        marks(v, schema).any { it.classification == Classification.PERSONAL && it.path.find(v)?.asSealed() != null }

    /**
     * [v] with its sealed values opened. Throws [SealException.Clear] if a sealing place holds a value in clear: someone
     * without the key may have put it there, and the application would trust it.
     */
    @JvmStatic
    fun unseal(v: Value, schema: Schema, key: DataKey): Value = unsealWith(v, schema, key, emptyList())

    /** As [unseal], opening write-only values (suite 3) with [identities]; without a data [key], only those. */
    @JvmStatic
    fun unsealWith(v: Value, schema: Schema, key: DataKey?, identities: List<Identity>): Value {
        val clear = clearPlaces(v, schema, sealsPersonal(v, schema))
        if (clear.isNotEmpty()) throw SealException.Clear(clear.map { it.toString() })
        return unsealAllowingClearWith(v, schema, key, identities)
    }

    /** As [unseal], accepting values in clear: for editing tools, which show and then seal them. */
    @JvmStatic
    fun unsealAllowingClear(v: Value, schema: Schema, key: DataKey): Value = unsealAllowingClearWith(v, schema, key, emptyList())

    /** As [unsealAllowingClear], opening write-only values with [identities]. */
    @JvmStatic
    fun unsealAllowingClearWith(v: Value, schema: Schema, key: DataKey?, identities: List<Identity>): Value {
        var out = v
        val opened = ArrayList<NovaPath>()
        // Each round opens the sealed values that classification reaches; one sealed inside another is reached next round.
        while (out.containsSealed()) {
            val before = opened.size
            for (m in marks(out, schema)) {
                val payload = m.path.find(out)?.asSealed() ?: continue
                out = replaceAt(out, m.path) { openValue(payload, schema, m.stable, key, identities) }
                opened.add(m.path)
            }
            if (opened.size == before) throw SealException.Unplaced("")
        }
        // Every opened value must still be classified: under `string @secret | int`, a sealed value is accepted by the
        // classified member but could hold an `int`.
        schema.validate(out).takeIf { it.isNotEmpty() }?.let { throw SealException.Invalid(it) }
        val classified = try {
            schema.classifySource(out)
        } catch (e: SchemaViolationException) {
            throw SealException.Invalid(e.issues)
        }
        opened.firstOrNull { p -> classified.none { q -> p.segments.size >= q.path.segments.size && p.segments.subList(0, q.path.segments.size) == q.path.segments } }
            ?.let { throw SealException.Unplaced(it.toString()) }
        return out
    }

    private fun isDirectiveLine(l: String): Boolean {
        if (!l.startsWith("@")) return false
        val n = l.drop(1).takeWhile { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }.length
        return n > 0 && (l.length == n + 1 || l[n + 1].isWhitespace())
    }

    /**
     * [src] with its `@seal` lines replaced by [stanzas], placed after `@nova` and `@schema`. Only the header (directives,
     * comments, blank lines) is touched: a block string in the body may hold a line that looks like one.
     */
    @JvmStatic
    fun withSealLines(src: String, stanzas: List<Stanza>): String {
        val lines = Regex("(?<=\n)").split(src).filter { it.isNotEmpty() }
        val header = lines.takeWhile { l -> l.trimEnd().let { it.isEmpty() || it.startsWith("#") || isDirectiveLine(it) } }.size
        fun isSeal(l: String) = l.trimEnd() == "@seal" || l.startsWith("@seal ")
        val head = lines.subList(0, header).filterNot(::isSeal).toMutableList()
        // Sealed values are NOVA 0.2: a document declaring 0.1 now declares 0.2.
        if (stanzas.isNotEmpty()) head.indexOfFirst { it.trimEnd() == "@nova 0.1" }.takeIf { it >= 0 }?.let { head[it] = head[it].replaceFirst("0.1", "0.2") }
        val at = head.indexOfLast { it.startsWith("@nova") || it.startsWith("@schema") } + 1
        if (at > 0 && !head[at - 1].endsWith("\n")) head[at - 1] += "\n"
        head.addAll(at, stanzas.map { "@seal ${it.toArg()}\n" })
        return head.joinToString("") + lines.subList(header, lines.size).joinToString("")
    }

    /** [root] with the value at singular [path] replaced by [f] of it. Throws [SealException.NoPlace]. */
    internal fun replaceAt(root: Value, path: NovaPath, f: (Value) -> Value): Value {
        fun go(cur: Value, i: Int): Value {
            if (i == path.segments.size) return f(cur)
            val seg = path.segments[i]
            fun none(): Nothing = throw SealException.NoPlace(path.toString())
            fun at(items: List<Value>): Int {
                val found = when (seg) {
                    is Segment.Index -> listOf(seg.index.toInt()).filter { it in items.indices }
                    is Segment.Match -> items.indices.filter { (items[it] as? RecordValue)?.get(seg.field) == seg.value }
                    is Segment.Key -> items.indices.filter { items[it] == seg.value }
                    else -> emptyList()
                }
                return found.singleOrNull() ?: none()
            }
            return when {
                cur is RecordValue && seg is Segment.Field -> {
                    val x = cur[seg.name] ?: none()
                    RecordValue(LinkedHashMap(cur.fields).apply { put(seg.name, go(x, i + 1)) })
                }
                cur is MapValue && (seg is Segment.Key || seg is Segment.Field) -> {
                    val k = if (seg is Segment.Key) seg.value else StringValue((seg as Segment.Field).name)
                    val n = cur.entries.indexOfFirst { it.first == k }.takeIf { it >= 0 } ?: none()
                    MapValue(cur.entries.toMutableList().apply { set(n, k to go(get(n).second, i + 1)) })
                }
                cur is ListValue -> at(cur.items).let { n -> ListValue(cur.items.toMutableList().apply { set(n, go(get(n), i + 1)) }) }
                cur is TupleValue -> at(cur.items).let { n -> TupleValue(cur.items.toMutableList().apply { set(n, go(get(n), i + 1)) }) }
                cur is SetValue -> at(cur.items).let { n -> SetValue(cur.items.toMutableList().apply { set(n, go(get(n), i + 1)) }) }
                cur is VariantValue && seg is Segment.Field && seg.name == cur.tag && cur.payload != null -> VariantValue(cur.tag, go(cur.payload!!, i + 1))
                else -> none()
            }
        }
        return go(root, 0)
    }
}
