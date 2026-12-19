package dev.novafile.nova

import java.util.Arrays

/** Text writer profiles (spec §4.10). Every profile produces text that parses back to an equal value. */
enum class Profile {
    /** Block layout for people; keys in stored order. */
    HUMAN,

    /** For LLMs: uniform record lists become tables, flow lists use `,` without a space. */
    COMPACT,

    /** Deterministic: [HUMAN] with record keys, set elements and map keys in canonical order. */
    CANONICAL,
}

/** Reading and writing NOVA text (spec §4). */
object NovaText {
    /** Maximum width of a line holding an inline list; longer lists are written as blocks. */
    private const val FLOW_WIDTH = 80

    /** Parse a data document and return its value. Throws [NovaException] on malformed input. */
    @JvmStatic
    fun parse(text: String): Value = parseDocument(text).value

    /** Parse a data document with its directives. Throws [NovaException] on malformed input. */
    @JvmStatic
    fun parseDocument(text: String): NovaDocument = TextParser(text).document()

    /**
     * [src] with its body changed to [value], keeping comments, blank lines, layout and the spelling of every value
     * that did not change: each changed value is written in flow syntax where the old one stood. That works where the
     * old value was written inline (on one line) and the structure around it is the same (records with the same keys
     * in the same order, lists of the same length), as when values are sealed or replaced. Returns null otherwise; the
     * caller then writes the body anew ([write]). Throws [NovaException] if [src] does not parse.
     */
    @JvmStatic
    fun rewrite(src: String, value: Value): String? {
        val p = TextParser(src).apply { spans = java.util.IdentityHashMap() }
        val old = p.document().value
        val spans = p.spans!!
        val edits = ArrayList<Triple<Int, Int, String>>()
        fun diff(a: Value, b: Value): Boolean {
            if (a == b) return true
            val mark = edits.size
            fun each(xs: List<Value>, ys: List<Value>) = xs.size == ys.size && xs.indices.all { diff(xs[it], ys[it]) }
            val same = when {
                a is RecordValue && b is RecordValue -> a.fields.keys.toList() == b.fields.keys.toList() && a.fields.keys.all { diff(a[it]!!, b[it]!!) }
                a is ListValue && b is ListValue -> each(a.items, b.items)
                a is TupleValue && b is TupleValue -> each(a.items, b.items)
                a is MapValue && b is MapValue -> a.entries.map { it.first } == b.entries.map { it.first } && each(a.entries.map { it.second }, b.entries.map { it.second })
                else -> null
            }
            // A container written inline is replaced whole; one written as a block must keep its shape.
            if (same == true) return true
            while (edits.size > mark) edits.removeAt(edits.size - 1)
            val at = spans[a]?.takeIf { it.size == 2 } ?: return false
            edits.add(Triple(at[0], at[1], flow(b)))
            return true
        }
        if (!diff(old, value)) return null
        val out = StringBuilder(src)
        for ((start, end, text) in edits.sortedByDescending { it.first }) out.replace(start, end, text)
        return out.toString()
    }

    /** Render [value] as a document body. */
    @JvmStatic
    @JvmOverloads
    fun write(value: Value, profile: Profile = Profile.HUMAN): String {
        val v = if (profile == Profile.CANONICAL) canonicalize(value) else value
        return Writer(profile == Profile.COMPACT).apply { body(v) }.out.toString()
    }

    /** Render directives followed by a body. */
    @JvmStatic
    @JvmOverloads
    fun writeDocument(document: NovaDocument, profile: Profile = Profile.HUMAN): String {
        val sb = StringBuilder()
        for (d in document.directives) {
            sb.append('@').append(d.name)
            if (d.argument.isNotEmpty()) sb.append(' ').append(d.argument)
            sb.append('\n')
        }
        if (document.directives.isNotEmpty() && profile != Profile.COMPACT) sb.append('\n')
        return sb.append(write(document.value, profile)).toString()
    }

    /** One flow value at the start of [text], and how many characters it took. Throws [NovaException]. */
    @JvmStatic
    fun parseFlowPrefix(text: String): Pair<Value, Int> = TextParser(text).flowPrefix()

    /** One flow value starting at offset [start] of [text], and the offset just past it. Throws [NovaException]. */
    @JvmStatic
    fun parseFlowAt(text: String, start: Int): Pair<Value, Int> = TextParser(text, start).flowPrefix()

    /** The single-line flow form of [value] (§4.7). */
    @JvmStatic
    fun flow(value: Value): String = StringBuilder().also { writeFlow(it, value, ", ") }.toString()

    /** Sort record keys by UTF-8 bytes and set elements and map entries by canonical encoding, recursively. */
    private fun canonicalize(v: Value): Value = when (v) {
        is ListValue -> ListValue(v.items.map(::canonicalize))
        is TupleValue -> TupleValue(v.items.map(::canonicalize))
        is SetValue -> SetValue(v.items.map(::canonicalize).sortedWith { a, b -> Arrays.compareUnsigned(a.canonicalBytes(), b.canonicalBytes()) })
        is MapValue -> MapValue(
            v.entries.map { (k, x) -> canonicalize(k) to canonicalize(x) }
                .sortedWith { a, b -> Arrays.compareUnsigned(a.first.canonicalBytes(), b.first.canonicalBytes()) },
        )
        is RecordValue -> RecordValue(
            v.fields.entries.sortedWith { a, b -> Arrays.compareUnsigned(a.key.toByteArray(Charsets.UTF_8), b.key.toByteArray(Charsets.UTF_8)) }
                .associateTo(LinkedHashMap()) { it.key to canonicalize(it.value) },
        )
        is VariantValue -> v.payload?.let { VariantValue(v.tag, canonicalize(it)) } ?: v
        else -> v
    }

    private fun isContainer(v: Value) = v is ListValue || v is TupleValue || v is SetValue || v is RecordValue || v is MapValue

    /** Text of a scalar that is not a string, or null for strings and containers. */
    private fun scalarText(v: Value): String? = when (v) {
        NullValue -> "null"
        is BoolValue -> v.value.toString()
        is IntValue -> v.value.toString()
        is FloatValue -> Scalars.floatText(v.value)
        is DecimalValue -> "@decimal(\"${Scalars.decimalText(v)}\")"
        is RationalValue -> v.value.toString()
        is TimestampValue -> "@timestamp(\"${Scalars.timestampText(v.value)}\")"
        is DurationValue -> "@duration(\"${Scalars.durationText(v.value)}\")"
        is BytesValue -> "@bytes(\"${java.util.Base64.getEncoder().encodeToString(v.value)}\")"
        else -> null
    }

    private fun writeFlow(o: StringBuilder, v: Value, sep: String) {
        scalarText(v)?.let {
            o.append(it)
            return
        }
        fun seq(items: List<Value>) = items.forEachIndexed { i, it ->
            if (i > 0) o.append(sep)
            writeFlow(o, it, sep)
        }
        when (v) {
            is StringValue -> o.append(if (Scalars.wordSafe(v.value)) v.value else Scalars.quote(v.value))
            is ListValue -> o.append('[').also { seq(v.items) }.append(']')
            is SetValue -> o.append("@set[").also { seq(v.items) }.append(']')
            is TupleValue -> {
                o.append('(')
                seq(v.items)
                if (v.items.size == 1) o.append(',')
                o.append(')')
            }
            is RecordValue -> {
                o.append('{')
                v.fields.entries.forEachIndexed { i, (k, x) ->
                    if (i > 0) o.append(sep)
                    o.append(Scalars.keyText(k)).append(": ")
                    writeFlow(o, x, sep)
                }
                o.append('}')
            }
            is MapValue -> {
                o.append("@map{")
                v.entries.forEachIndexed { i, (k, x) ->
                    if (i > 0) o.append(sep)
                    writeFlow(o, k, sep)
                    o.append(" => ")
                    writeFlow(o, x, sep)
                }
                o.append('}')
            }
            is VariantValue if v.tag.startsWith("@") -> {
                val arg = (v.payload as? StringValue)?.value ?: java.util.Base64.getEncoder().encodeToString((v.payload as BytesValue).value)
                o.append(v.tag).append('(').append(Scalars.quote(arg)).append(')')
            }
            is VariantValue -> {
                o.append('!').append(Scalars.keyText(v.tag))
                v.payload?.let {
                    o.append('(')
                    writeFlow(o, it, sep)
                    o.append(')')
                }
            }
            else -> error("unreachable")
        }
    }

    /** Whether [s] survives a round trip as a `|`/`|-` block string. */
    private fun blockStringOk(s: String): Boolean {
        val body = s.removeSuffix("\n")
        return s.contains('\n') &&
            !s.endsWith("\n\n") &&
            s.none { Character.isISOControl(it) && it != '\n' && it != '\t' } &&
            body.split('\n').none { it.isNotEmpty() && it.isBlank() } &&
            !body.endsWith('\n') &&
            body.isNotEmpty()
    }

    private class Writer(val compact: Boolean) {
        val out = StringBuilder()
        private val sep = if (compact) "," else ", "

        private fun pad(n: Int) = repeat(n) { out.append(' ') }
        private fun flow(v: Value) = StringBuilder().also { writeFlow(it, v, sep) }.toString()

        private fun wantsBlock(v: Value, used: Int): Boolean = when (v) {
            is RecordValue -> v.fields.isNotEmpty()
            is ListValue -> v.items.isNotEmpty() &&
                (v.items.any(::isContainer) || used + flow(v).length > FLOW_WIDTH || tableFields(v.items) != null)
            is StringValue -> blockStringOk(v.value)
            is VariantValue -> v.payload.let { (it is RecordValue && it.fields.isNotEmpty()) || (it is ListValue && it.items.isNotEmpty()) }
            else -> false
        }

        /** Columns if [l] is written as a table (compact profile only): ≥ 2 records of scalars, at least half dense. */
        private fun tableFields(l: List<Value>): List<String>? {
            if (!compact || l.size < 2) return null
            val fields = ArrayList<String>()
            var present = 0L
            for (v in l) {
                if (v !is RecordValue || v.fields.isEmpty()) return null
                for ((k, x) in v.fields) {
                    if (isContainer(x)) return null
                    if (k !in fields) {
                        if (fields.size == 64) return null
                        fields.add(k)
                    }
                    present++
                }
            }
            return if (present * 2 >= fields.size.toLong() * l.size) fields else null
        }

        private fun scalarLine(v: Value) = if (v is StringValue && Scalars.plainSafe(v.value)) v.value else flow(v)

        private fun valueAfterMarker(v: Value, indent: Int, used: Int) {
            if (!wantsBlock(v, used)) {
                out.append(' ').append(scalarLine(v)).append('\n')
                return
            }
            when (v) {
                is StringValue -> {
                    out.append(if (v.value.endsWith('\n')) " |\n" else " |-\n")
                    for (line in v.value.removeSuffix("\n").split('\n')) {
                        if (line.isNotEmpty()) {
                            pad(indent + 2)
                            out.append(line)
                        }
                        out.append('\n')
                    }
                }
                is VariantValue -> {
                    out.append(" !").append(Scalars.keyText(v.tag)).append('\n')
                    block(v.payload!!, indent + 2)
                }
                else -> {
                    out.append('\n')
                    block(v, indent + 2)
                }
            }
        }

        private fun block(v: Value, indent: Int) {
            when (v) {
                is RecordValue -> v.fields.forEach { (k, x) -> entry(k, x, indent, true) }
                is ListValue -> v.items.forEach { item(it, indent) }
                else -> error("unreachable")
            }
        }

        private fun entry(k: String, v: Value, indent: Int, padLine: Boolean) {
            val key = Scalars.keyText(k)
            if (padLine) pad(indent)
            out.append(key)
            val fields = (v as? ListValue)?.let { tableFields(it.items) }
            if (fields != null) {
                table((v as ListValue).items, fields, indent)
            } else {
                out.append(':')
                valueAfterMarker(v, indent, indent + key.length + 2)
            }
        }

        fun table(l: List<Value>, fields: List<String>, indent: Int) {
            out.append('[').append(l.size).append("]{").append(fields.joinToString(",") { Scalars.keyText(it) }).append("}:\n")
            for (row in l) {
                val r = (row as RecordValue).fields
                pad(indent + 2)
                out.append(fields.joinToString(sep) { f -> r[f]?.let(::flow) ?: "" }.trimEnd()).append('\n')
            }
        }

        private fun item(v: Value, indent: Int) {
            pad(indent)
            out.append('-')
            when {
                v is RecordValue && v.fields.isNotEmpty() -> {
                    out.append(' ')
                    v.fields.entries.forEachIndexed { i, (k, x) -> entry(k, x, indent + 2, i > 0) }
                }
                v is ListValue && wantsBlock(v, indent + 2) -> {
                    out.append('\n')
                    block(v, indent + 2)
                }
                else -> valueAfterMarker(v, indent, indent + 2)
            }
        }

        fun body(v: Value) {
            when {
                v is RecordValue && v.fields.isNotEmpty() -> block(v, 0)
                v is ListValue && v.items.isNotEmpty() -> tableFields(v.items)?.let { table(v.items, it, 0) } ?: block(v, 0)
                else -> out.append(flow(v)).append('\n')
            }
        }
    }
}
