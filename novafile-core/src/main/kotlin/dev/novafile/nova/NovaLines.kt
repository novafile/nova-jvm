package dev.novafile.nova

/** A table column of NOVA Lines and binary streams (proposal 0002 §4.2). */
sealed interface Column {
    /** A plain column. */
    data class Field(val name: String) : Column

    /** A nested column `name{…}`: its cells are tuples of the sub-columns. */
    data class Nested(val name: String, val columns: List<Column>) : Column

    /** The rest column `..`: a record of the fields no other column takes. */
    data object Rest : Column

    val columnName: String? get() = (this as? Field)?.name ?: (this as? Nested)?.name

    companion object {
        /** Names are unique within each pair of braces, `..` is last, and nested columns are not empty. */
        @JvmStatic
        fun validate(cols: List<Column>) {
            val seen = HashSet<String>()
            cols.forEachIndexed { i, c ->
                if (c == Rest) require(i == cols.size - 1) { "`..` must be the last column of its braces" }
                c.columnName?.let { require(seen.add(it)) { "duplicate column ${Scalars.quote(it)}" } }
                if (c is Nested) {
                    require(c.columns.isNotEmpty()) { "nested column ${Scalars.quote(c.name)} has no sub-columns" }
                    validate(c.columns)
                }
            }
        }

        /** Parse a column spec `{a, b{c}, ..}`. Throws [IllegalArgumentException]. */
        @JvmStatic
        fun parse(spec: String): List<Column> = try {
            TextParser(spec).columnsLine()
        } catch (e: NovaException) {
            throw IllegalArgumentException(e.reason)
        }

        /** `{a, b{c}, ..}` */
        @JvmStatic
        fun text(cols: List<Column>): String = cols.joinToString(", ", "{", "}") {
            when (it) {
                is Field -> Scalars.keyText(it.name)
                is Nested -> Scalars.keyText(it.name) + text(it.columns)
                Rest -> ".."
            }
        }
    }
}

/**
 * The schema side of positional streams (SPEC §4.12): records of the schema's list `@root` as tuples. The
 * schema module provides it (`Schema.positional()`).
 */
interface PositionalCodec {
    /** `name@version#fingerprint`, which a positional stream's `@schema` must equal. */
    val reference: String

    /** One record as a positional tuple. Throws [IllegalArgumentException]. */
    fun encodeItem(value: Value): Value

    /** One positional tuple as a validated record. Throws [IllegalArgumentException]. */
    fun decodeItem(value: Value): Value
}

/** How a stream segment's records are written. */
sealed interface StreamMode {
    /** One flow value per record (the JSONL equivalent). */
    data object Values : StreamMode

    /** Table rows under these columns. */
    data class Table(val columns: List<Column>) : StreamMode

    /** Positional tuples under a schema (SPEC §4.12). */
    data object Positional : StreamMode
}

/** The header of a stream segment: `@nova`, `@schema`, `@key`, `@columns` or `@mode`, and extensions. */
data class StreamHeader @JvmOverloads constructor(
    val nova: String? = null,
    val schema: String? = null,
    val key: String? = null,
    val mode: StreamMode = StreamMode.Values,
    val extensions: List<Pair<String, String>> = emptyList(),
)

/** How a segment ended: with a matching end marker, without one, or with one that does not match. */
enum class StreamStatus { COMPLETE, OPEN, CORRUPT }

/** One segment of a stream: its header, how many records were read, and its status. */
data class StreamSegment(val header: StreamHeader, val count: Int, val status: StreamStatus, val message: String? = null, val revision: String? = null)

/** A line or frame that was skipped, at its 1-based line number (NOVA Lines) or byte offset (binary). */
data class SkippedEntry(val at: Int, val message: String)

/** The result of reading a record stream in recovering mode. */
data class StreamRead(val records: List<Value>, val skipped: List<SkippedEntry>, val segments: List<StreamSegment>) {
    /** The stream as the list value it denotes. */
    val value: ListValue get() = ListValue(records)
}

/** Row encoding and decoding under columns (proposal 0002 §4.2). */
internal object Rows {
    private val ABSENT = VariantValue("_")

    fun decode(cols: List<Column>, cells: List<Value?>): RecordValue {
        require(cells.size == cols.size) { "row has ${cells.size} cells; the columns declare ${cols.size}" }
        return level(cols, cells, "")
    }

    private fun level(cols: List<Column>, cells: List<Value?>, at: String): RecordValue {
        val out = LinkedHashMap<String, Value>()
        fun put(name: String, v: Value) = require(out.put(name, v) == null) { "$at$name: duplicate field" }
        cols.zip(cells).forEach { (col, cell) ->
            val v = cell ?: return@forEach
            when (col) {
                is Column.Field -> put(col.name, v)
                is Column.Nested -> put(
                    col.name,
                    if (v is TupleValue) {
                        require(v.items.size == col.columns.size) { "$at${col.name}: tuple has ${v.items.size} elements; the column declares ${col.columns.size} sub-columns" }
                        level(col.columns, v.items.map { if (it == ABSENT) null else it }, "$at${col.name}.")
                    } else {
                        v
                    },
                )
                Column.Rest -> {
                    require(v is RecordValue) { "$at..: the rest cell must be empty or a record, found ${NovaPath.kindName(v)}" }
                    for ((k, x) in v.fields) {
                        require(cols.none { it.columnName == k }) { "$at$k: a declared column cannot also appear in the rest cell" }
                        put(k, x)
                    }
                }
            }
        }
        return RecordValue(out)
    }

    fun encode(cols: List<Column>, r: RecordValue, at: String = ""): List<Value?> {
        if (Column.Rest !in cols) {
            r.fields.keys.firstOrNull { k -> cols.none { it.columnName == k } }?.let { throw IllegalArgumentException("$at$it: no column for this field (add it, or `..`)") }
        }
        return cols.map { col ->
            when (col) {
                is Column.Field -> r[col.name]
                is Column.Nested -> when (val v = r[col.name]) {
                    null -> null
                    is TupleValue -> throw IllegalArgumentException("$at${col.name}: a tuple cannot be written under a nested column")
                    is RecordValue -> if (fits(col.columns, v)) TupleValue(encode(col.columns, v, "$at${col.name}.").map { it ?: ABSENT }) else v
                    else -> v
                }
                Column.Rest -> r.fields.filterKeys { k -> cols.none { it.columnName == k } }.takeIf { it.isNotEmpty() }?.let { RecordValue(it) }
            }
        }
    }

    private fun fits(subs: List<Column>, r: RecordValue): Boolean = r.fields.all { (k, v) ->
        if (v == ABSENT) return@all false
        when (val c = subs.firstOrNull { it.columnName == k }) {
            is Column.Nested -> v !is TupleValue
            null -> Column.Rest in subs
            else -> c.columnName != null
        }
    }

    fun line(cells: List<Value?>): String {
        require(!(cells.size == 1 && cells[0] == null)) { "a one-column row with an empty cell would be a blank line" }
        return cells.joinToString(", ") { it?.let(NovaText::flow) ?: "" }
    }
}

/**
 * NOVA Lines (`.novl`, proposal 0002 §4.2): a text stream of one record per line, in value, table or
 * positional mode, with segments, `@key` uniqueness and an `@end` trailer.
 */
object NovaLines {
    /** The media type proposed for NOVA Lines. */
    const val MEDIA_TYPE = "application/nova-lines"
    private val ACCEPTED_VERSIONS = setOf("0.1", "0.2")

    internal fun checkVersion(arg: String) {
        require(Regex("(0|[1-9][0-9]*)[.](0|[1-9][0-9]*)").matches(arg)) { "invalid language version \"$arg\" (expected MAJOR.MINOR, e.g. 0.1)" }
        require(arg in ACCEPTED_VERSIONS) { "this stream requires NOVA $arg; stream readers here accept 0.1 and 0.2" }
    }

    internal fun checkFingerprint(declared: String?, codec: PositionalCodec) {
        require(declared != null && '#' in declared && declared == codec.reference) {
            "@mode positional needs @schema with exactly this schema's fingerprint, ${codec.reference}; found ${declared?.let(Scalars::quote) ?: "none"}"
        }
    }

    /** Read [text] in recovering mode: malformed lines are skipped and reported, reading goes on. */
    @JvmStatic
    @JvmOverloads
    fun read(text: String, positional: PositionalCodec? = null): StreamRead = Reader(positional).run(text, strict = false)

    /** Read [text] strictly: the first malformed line throws [NovaException]. */
    @JvmStatic
    @JvmOverloads
    fun readStrict(text: String, positional: PositionalCodec? = null): StreamRead {
        val r = Reader(positional).run(text, strict = true)
        r.skipped.firstOrNull()?.let { throw NovaException(it.message, line = it.at, column = 1) }
        return r
    }

    /** The header lines of a segment, for writers that emit records one by one. Throws [IllegalArgumentException]. */
    @JvmStatic
    @JvmOverloads
    fun headerText(header: StreamHeader = StreamHeader(), positional: PositionalCodec? = null): String {
        val sb = StringBuilder()
        sb.append("@nova ").append(header.nova ?: "0.2").append('\n')
        header.schema?.let { sb.append("@schema ").append(it).append('\n') }
        header.key?.let { sb.append("@key ").append(Scalars.keyText(it)).append('\n') }
        when (val m = header.mode) {
            StreamMode.Values -> {}
            is StreamMode.Table -> sb.append("@columns ").append(Column.text(m.columns)).append('\n')
            StreamMode.Positional -> {
                requireNotNull(positional) { "a positional stream needs its schema" }
                checkFingerprint(header.schema, positional)
                sb.append("@mode positional\n")
            }
        }
        for ((n, a) in header.extensions) sb.append('@').append(n).append(if (a.isEmpty()) "" else " $a").append('\n')
        return sb.toString()
    }

    /** One record as a line (with its line break) in the [header]'s mode. Throws [IllegalArgumentException]. */
    @JvmStatic
    @JvmOverloads
    fun recordText(record: Value, header: StreamHeader = StreamHeader(), positional: PositionalCodec? = null): String = when (val m = header.mode) {
        StreamMode.Values -> NovaText.flow(record)
        is StreamMode.Table -> Rows.line(Rows.encode(m.columns, record as? RecordValue ?: throw IllegalArgumentException("table mode writes records, found ${NovaPath.kindName(record)}")))
        StreamMode.Positional -> NovaText.flow((positional ?: throw IllegalArgumentException("a positional stream needs its schema")).encodeItem(record))
    } + "\n"

    /** Write [records] as one segment with an `@end` trailer, in the [header]'s mode. Throws [IllegalArgumentException]. */
    @JvmStatic
    @JvmOverloads
    fun write(records: List<Value>, header: StreamHeader = StreamHeader(), positional: PositionalCodec? = null): String {
        val sb = StringBuilder(headerText(header, positional))
        for (r in records) sb.append(recordText(r, header, positional))
        return sb.append("@end ").append(records.size).append('\n').toString()
    }

    /**
     * An incremental NOVA Lines reader: feed it one line at a time with [line], then call [finish]. Records come
     * back from [line]; malformed lines throw [IllegalArgumentException] or [NovaException] with the problem, and
     * the reader stays usable (recovering mode: skip the line and go on).
     */
    class Reader @JvmOverloads constructor(private val positional: PositionalCodec? = null) {
        /** The number of the last line fed, 1-based. */
        var lineNumber = 0
            private set
        private var header = StreamHeader()
        private var count = 0
        private var ended: Pair<StreamStatus, Pair<String?, String?>>? = null
        private val keys = HashSet<Key>()
        private val segments = ArrayList<StreamSegment>()
        private var rejected = false
        private var started = false
        private var bom = true

        /** Read one line (without its line break). Returns the record it holds, or null for blank, comment and directive lines. */
        fun line(raw: String): Value? {
            lineNumber++
            var l = raw.removeSuffix("\r")
            if (bom) {
                l = l.removePrefix("\uFEFF")
                bom = false
            }
            val t = l.trimStart()
            if (t.isEmpty() || t.startsWith("#")) return null
            val d = directive(l) ?: return record(l)
            try {
                directive(d.first, d.second)
            } catch (e: RuntimeException) {
                // The records that follow cannot be interpreted; skip them up to the next segment.
                rejected = true
                throw e
            }
            return null
        }

        /** Close the last segment and return all segments. */
        fun finish(): List<StreamSegment> {
            close()
            return segments
        }

        internal fun run(text: String, strict: Boolean): StreamRead {
            val records = ArrayList<Value>()
            val skipped = ArrayList<SkippedEntry>()
            for (raw in text.split('\n')) {
                try {
                    line(raw)?.let(records::add)
                } catch (e: IllegalArgumentException) {
                    skipped.add(SkippedEntry(lineNumber, e.message ?: "invalid line"))
                    if (strict) break
                } catch (e: NovaException) {
                    skipped.add(SkippedEntry(lineNumber, e.reason))
                    if (strict) break
                }
            }
            return StreamRead(records, skipped, finish())
        }

        private fun close() {
            val (status, extra) = ended ?: (StreamStatus.OPEN to (null to null))
            segments.add(StreamSegment(header, count, status, extra.first, extra.second))
            header = StreamHeader()
            count = 0
            ended = null
            keys.clear()
            rejected = false
            started = false
        }

        /** `@name arg` when the line is a known directive, else null (a record, even if it starts with `@`). */
        private fun directive(l: String): Pair<String, String>? {
            if (!l.startsWith("@")) return null
            val rest = l.substring(1)
            val end = rest.indexOfFirst { it == ' ' || it == '\t' }.let { if (it < 0) rest.length else it }
            val name = rest.substring(0, end)
            val known = name in setOf("nova", "schema", "key", "columns", "mode", "end") || name.startsWith("x-")
            if (!known) return null
            var arg = rest.substring(end).trim()
            val ownComments = name == "columns" || (name == "key" && arg.startsWith("\""))
            val c = arg.indexOf(" #")
            if (c >= 0 && !ownComments) arg = arg.substring(0, c).trimEnd()
            return name to arg
        }

        private fun directive(name: String, arg: String) {
            if ((name == "nova" || name == "schema") && (started || ended != null)) {
                close()
            } else {
                require(ended == null) { "@$name after @end; only @nova or @schema may start a new segment" }
            }
            header = when (name) {
                "nova" -> {
                    checkVersion(arg)
                    header.copy(nova = arg)
                }
                "schema" -> header.copy(schema = arg)
                "key" -> {
                    val key = if (arg.startsWith("\"")) {
                        val (s, n) = TextParser(arg).quotedPrefix()
                        require(arg.substring(n).isBlank()) { "unexpected content after the quoted argument" }
                        s
                    } else {
                        require(arg.isNotEmpty() && arg.none { it in ".[] " }) { "@key needs a top-level field name, found ${Scalars.quote(arg)}" }
                        arg
                    }
                    header.copy(key = key)
                }
                "columns" -> {
                    require(header.mode != StreamMode.Positional) { "@columns cannot be used together with @mode positional" }
                    header.copy(mode = StreamMode.Table(TextParser(arg).columnsLine()))
                }
                "mode" -> {
                    require(arg == "positional") { "unknown @mode ${Scalars.quote(arg)}; NOVA Lines knows `positional`" }
                    require(header.mode !is StreamMode.Table) { "@mode positional cannot be used together with @columns" }
                    val codec = positional ?: throw IllegalArgumentException("@mode positional needs the schema it was written for")
                    checkFingerprint(header.schema, codec)
                    header.copy(mode = StreamMode.Positional)
                }
                "end" -> {
                    val parts = arg.split(Regex("\\s+")).filter { it.isNotEmpty() }
                    val n = parts.firstOrNull()?.toIntOrNull()?.takeIf { it >= 0 } ?: throw IllegalArgumentException("@end needs a record count")
                    require(parts.size <= 2) { "@end takes a count and an optional revision" }
                    ended = if (n == count) StreamStatus.COMPLETE to (null to parts.getOrNull(1)) else StreamStatus.CORRUPT to ("@end declares $n records, but $count were read" to parts.getOrNull(1))
                    header
                }
                else -> header.copy(extensions = header.extensions + (name to arg))
            }
        }

        private fun record(l: String): Value {
            started = true
            require(ended == null) { "record after @end; start a new segment with @nova or @schema" }
            require(!rejected) { "record under an invalid header directive; skipped until the next segment" }
            val v = when (val m = header.mode) {
                StreamMode.Values -> TextParser(l).flowLine()
                is StreamMode.Table -> Rows.decode(m.columns, TextParser(l).rowLine())
                StreamMode.Positional -> (positional ?: throw IllegalArgumentException("@mode positional needs a schema")).decodeItem(TextParser(l).flowLine())
            }
            header.key?.let { key ->
                val k = (v as? RecordValue)?.get(key) ?: throw IllegalArgumentException("record has no @key field ${Scalars.quote(key)}")
                require(keys.add(Key(k))) { "duplicate @key $key value ${NovaText.flow(k)}" }
            }
            count++
            return v
        }
    }
}
