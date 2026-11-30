package dev.novafile.nova

/** Comparison operators of path filters (§7.1). */
enum class CmpOp(val symbol: String) {
    EQ("="), NE("!="), LT("<"), LE("<="), GT(">"), GE(">="), EXISTS(""), ABSENT(""), IN(" in ");

    /** Whether `left op right` holds (§7.1 filter comparisons). */
    fun holds(left: Value, right: Value): Boolean {
        val ord = compareForFilter(left, right)
        return when (this) {
            EQ -> ord?.let { it == 0 } ?: (left == right)
            NE -> !(ord?.let { it == 0 } ?: (left == right))
            LT -> ord != null && ord < 0
            LE -> ord != null && ord <= 0
            GT -> ord != null && ord > 0
            GE -> ord != null && ord >= 0
            EXISTS -> true
            ABSENT -> false
            IN -> right is ListValue && right.items.any { EQ.holds(left, it) }
        }
    }

    private companion object {
        fun compareForFilter(a: Value, b: Value): Int? = when {
            a is IntValue && b is IntValue -> a.value.compareTo(b.value)
            a is StringValue && b is StringValue -> compareCodePoints(a.value, b.value)
            a is BoolValue && b is BoolValue -> a.value.compareTo(b.value)
            a is TimestampValue && b is TimestampValue -> a.value.compareTo(b.value)
            a is TimestampValue && b is StringValue -> runCatching { a.value.compareTo(Scalars.parseTimestamp(b.value)) }.getOrNull()
            a is StringValue && b is TimestampValue -> runCatching { Scalars.parseTimestamp(a.value).compareTo(b.value) }.getOrNull()
            a is DurationValue && b is DurationValue -> a.value.compareTo(b.value)
            a is DurationValue && b is StringValue -> runCatching { a.value.compareTo(Scalars.parseDuration(b.value)) }.getOrNull()
            a is StringValue && b is DurationValue -> runCatching { Scalars.parseDuration(a.value).compareTo(b.value) }.getOrNull()
            else -> Numbers.compare(a, b)
        }

        /** Strings order by code point (UTF-16 order differs above the BMP). */
        fun compareCodePoints(a: String, b: String): Int {
            var i = 0
            var j = 0
            while (i < a.length && j < b.length) {
                val x = a.codePointAt(i)
                val y = b.codePointAt(j)
                if (x != y) return x.compareTo(y)
                i += Character.charCount(x)
                j += Character.charCount(y)
            }
            return (a.length - i).compareTo(b.length - j)
        }
    }
}

/** One step of a [NovaPath]. */
sealed interface Segment {
    /** `.name`: a record field, or a map entry with that string key. */
    data class Field(val name: String) : Segment

    /** `[n]`: a list or tuple element (negative counts from the end), or a map entry with that int key. */
    data class Index(val index: Long) : Segment

    /** `[field=v]`: the unique list element whose field equals `v`. */
    data class Match(val field: String, val value: Value) : Segment

    /** `[v]`: a map entry, set element, unique list element, or (for a string) record field. */
    data class Key(val value: Value) : Segment

    /** `[*]`: every element or value (queries only). */
    data object All : Segment

    /** `[?p op v]`, `[?p]`, `[?!p]`, `[?p in [..]]` (queries only). */
    data class Filter(val path: NovaPath, val op: CmpOp, val value: Value) : Segment

    /** `.{a,b}`: only these fields (last segment, queries only). */
    data class Project(val fields: List<String>) : Segment
}

/** Why a path did not resolve (§7.2). */
class PathException(val kind: Kind, val at: NovaPath, message: String) : RuntimeException(message) {
    enum class Kind { NOT_FOUND, AMBIGUOUS, TYPE, NOT_SINGULAR }
}

/** A path into a value (spec §7.1). */
data class NovaPath(val segments: List<Segment>) {
    val isRoot get() = segments.isEmpty()

    /** Without `[*]`, filters or a projection: addresses at most one location. */
    val isSingular get() = segments.none { it is Segment.All || it is Segment.Filter || it is Segment.Project }

    operator fun plus(other: NovaPath) = NovaPath(segments + other.segments)
    operator fun plus(seg: Segment) = NovaPath(segments + seg)

    /** The value at this singular path. Throws [PathException]. */
    fun get(root: Value): Value {
        var cur = root
        segments.forEachIndexed { i, seg ->
            if (seg is Segment.All || seg is Segment.Filter || seg is Segment.Project) {
                throw PathException(PathException.Kind.NOT_SINGULAR, this, "path $this uses `[*]` or a projection, which is not allowed here")
            }
            cur = step(cur, seg, NovaPath(segments.subList(0, i)), NovaPath(segments.subList(0, i + 1)))
        }
        return cur
    }

    /** The value at this path, or null when it does not resolve. */
    fun find(root: Value): Value? = try {
        get(root)
    } catch (_: PathException) {
        null
    }

    override fun toString(): String {
        if (segments.isEmpty()) return "."
        val sb = StringBuilder()
        segments.forEachIndexed { i, seg ->
            when (seg) {
                is Segment.Field -> {
                    if (i > 0) sb.append('.')
                    sb.append(Scalars.keyText(seg.name))
                }
                is Segment.Index -> sb.append('[').append(seg.index).append(']')
                is Segment.Match -> sb.append('[').append(Scalars.keyText(seg.field)).append('=').append(NovaText.flow(seg.value)).append(']')
                is Segment.Key -> {
                    val v = seg.value
                    sb.append('[').append(if (v is StringValue && '=' in v.value) Scalars.quote(v.value) else NovaText.flow(v)).append(']')
                }
                Segment.All -> sb.append("[*]")
                is Segment.Filter -> when (seg.op) {
                    CmpOp.EXISTS -> sb.append("[?").append(seg.path).append(']')
                    CmpOp.ABSENT -> sb.append("[?!").append(seg.path).append(']')
                    else -> sb.append("[?").append(seg.path).append(seg.op.symbol).append(NovaText.flow(seg.value)).append(']')
                }
                is Segment.Project -> sb.append(".{").append(seg.fields.joinToString(",") { Scalars.keyText(it) }).append('}')
            }
        }
        return sb.toString()
    }

    companion object {
        @JvmField val ROOT = NovaPath(emptyList())
        private const val MAX_DEPTH = 128

        /** Parse a path (§7.1); the root is `""` or `.`. Throws [IllegalArgumentException]. */
        @JvmStatic
        fun parse(text: String): NovaPath {
            val s = text.trim()
            if (s.isEmpty() || s == ".") return ROOT
            val (p, n) = parsePrefix(s, 0)
            require(n == s.length) { "unexpected \"${s.substring(n)}\" in path" }
            return p
        }

        /** A path at the start of [s], and how many characters it took. */
        internal fun parsePrefix(s: String, depth: Int): Pair<NovaPath, Int> = parseAt(s, 0, depth)

        /** A path starting at offset [start] of [s], and the offset just past it; no copies of the rest of [s]. */
        internal fun parseAt(s: String, start: Int, depth: Int): Pair<NovaPath, Int> {
            require(depth <= MAX_DEPTH) { "filters nest deeper than $MAX_DEPTH levels" }
            var i = start
            val segs = ArrayList<Segment>()
            var first = true
            while (true) {
                val c = s.getOrNull(i)
                when {
                    c == '[' -> {
                        val (seg, end) = selector(s, i + 1, depth)
                        i = end
                        segs.add(seg)
                    }
                    c == '.' && !first -> {
                        i++
                        if (s.getOrNull(i) == '{') {
                            i++
                            val fields = ArrayList<String>()
                            while (true) {
                                while (s.getOrNull(i) == ' ') i++
                                val (name, end) = name(s, i)
                                i = end
                                fields.add(name)
                                while (s.getOrNull(i) == ' ') i++
                                when (s.getOrNull(i)) {
                                    ',' -> i++
                                    '}' -> {
                                        i++
                                        break
                                    }
                                    else -> throw IllegalArgumentException("expected `,` or `}` in projection")
                                }
                            }
                            segs.add(Segment.Project(fields))
                        } else {
                            val (name, end) = name(s, i)
                            i = end
                            segs.add(Segment.Field(name))
                        }
                    }
                    first && c != null && (Scalars.isIdentStart(c) || c == '"') -> {
                        val (name, end) = name(s, i)
                        i = end
                        segs.add(Segment.Field(name))
                    }
                    else -> break
                }
                first = false
            }
            val proj = segs.indexOfFirst { it is Segment.Project }
            require(proj < 0 || proj == segs.size - 1) { "a projection must be the last path segment" }
            return NovaPath(segs) to i
        }

        private fun name(s: String, at: Int): Pair<String, Int> = when {
            s.getOrNull(at) == '"' -> try {
                TextParser(s, at).quotedPrefix()
            } catch (e: NovaException) {
                throw IllegalArgumentException(e.reason)
            }
            s.getOrNull(at)?.let(Scalars::isIdentStart) == true -> {
                var j = at
                while (s.getOrNull(j)?.let(Scalars::isIdentChar) == true) j++
                s.substring(at, j) to j
            }
            else -> throw IllegalArgumentException("expected a field name at \"${s.substring(at, minOf(s.length, at + 12))}\"")
        }

        private fun flowAt(s: String, at: Int): Pair<Value, Int> = try {
            TextParser(s, at).flowPrefix()
        } catch (e: NovaException) {
            throw IllegalArgumentException(e.reason)
        }

        /** The selector starting at [at] (just after `[`), through its `]`; returns the offset past it. */
        private fun selector(s: String, at: Int, depth: Int): Pair<Segment, Int> {
            fun close(from: Int): Int {
                var j = from
                while (s.getOrNull(j) == ' ') j++
                require(s.getOrNull(j) == ']') { "expected `]` to close selector" }
                return j + 1
            }
            if (s.getOrNull(at) == '*') return Segment.All to close(at + 1)
            if (s.getOrNull(at) == '?') {
                var j = at + 1
                val negated = s.getOrNull(j) == '!'
                if (negated) j++
                while (s.getOrNull(j) == ' ') j++
                val (lhs, end) = parseAt(s, j, depth + 1)
                require(!lhs.isRoot && lhs.isSingular) { "a filter needs a field path, e.g. [?replicas>3]" }
                j = end
                while (s.getOrNull(j) == ' ') j++
                if (s.getOrNull(j) == ']') return Segment.Filter(lhs, if (negated) CmpOp.ABSENT else CmpOp.EXISTS, NullValue) to close(j)
                require(!negated) { "`[?!path]` tests absence and takes no comparison" }
                if (s.startsWith("in", j) && s.getOrNull(j + 2).let { it == ' ' || it == '[' }) {
                    var k = j + 2
                    while (s.getOrNull(k) == ' ') k++
                    val (v, vend) = flowAt(s, k)
                    require(v is ListValue) { "`in` needs a list, e.g. [?tier in [web, api]]" }
                    return Segment.Filter(lhs, CmpOp.IN, v) to close(vend)
                }
                val (op, len) = listOf("!=" to CmpOp.NE, "<=" to CmpOp.LE, ">=" to CmpOp.GE, "==" to CmpOp.EQ, "=" to CmpOp.EQ, "<" to CmpOp.LT, ">" to CmpOp.GT)
                    .firstOrNull { s.startsWith(it.first, j) }?.let { it.second to it.first.length }
                    ?: throw IllegalArgumentException("expected a comparison operator (= != < <= > >= in) in filter")
                j += len
                while (s.getOrNull(j) == ' ') j++
                val (v, vend) = flowAt(s, j)
                return Segment.Filter(lhs, op, v) to close(vend)
            }
            if (s.getOrNull(at)?.let(Scalars::isIdentStart) == true) {
                var n = at
                while (s.getOrNull(n)?.let(Scalars::isIdentChar) == true) n++
                var j = n
                while (s.getOrNull(j) == ' ') j++
                if (s.getOrNull(j) == '=') {
                    j++
                    while (s.getOrNull(j) == ' ') j++
                    val (v, vend) = flowAt(s, j)
                    return Segment.Match(s.substring(at, n), v) to close(vend)
                }
            }
            val (v, vend) = flowAt(s, at)
            val seg = if (v is IntValue && v.value.bitLength() < 64) Segment.Index(v.value.toLong()) else Segment.Key(v)
            return seg to close(vend)
        }

        /** One singular step from [cur]; [here] is the path up to [cur], [upto] includes the step. */
        internal fun step(cur: Value, seg: Segment, here: NovaPath, upto: NovaPath): Value {
            fun type(expected: String): Nothing =
                throw PathException(PathException.Kind.TYPE, here, "at $here: expected $expected, found ${kindName(cur)}")
            fun notFound(): Nothing = throw PathException(PathException.Kind.NOT_FOUND, upto, "path $upto not found")
            fun unique(matches: List<Value>): Value = when (matches.size) {
                1 -> matches[0]
                0 -> notFound()
                else -> throw PathException(PathException.Kind.AMBIGUOUS, upto, "selector $upto matches ${matches.size} elements; expected exactly one")
            }
            return when (seg) {
                is Segment.Field -> when (cur) {
                    is RecordValue -> cur[seg.name] ?: notFound()
                    is MapValue -> cur.entries.firstOrNull { (k, _) -> k is StringValue && k.value == seg.name }?.second ?: notFound()
                    else -> type("record")
                }
                is Segment.Index -> when (cur) {
                    is ListValue -> resolveIndex(seg.index, cur.items.size)?.let { cur.items[it] } ?: notFound()
                    is TupleValue -> resolveIndex(seg.index, cur.items.size)?.let { cur.items[it] } ?: notFound()
                    is MapValue -> cur.entries.firstOrNull { (k, _) -> k == IntValue(seg.index) }?.second ?: notFound()
                    else -> type("list")
                }
                is Segment.Match -> when (cur) {
                    is ListValue -> unique(cur.items.filter { (it as? RecordValue)?.get(seg.field) == seg.value })
                    else -> type("list")
                }
                is Segment.Key -> when (cur) {
                    is MapValue -> cur.entries.firstOrNull { (k, _) -> k == seg.value }?.second ?: notFound()
                    is SetValue -> cur.items.firstOrNull { it == seg.value } ?: notFound()
                    is ListValue -> unique(cur.items.filter { it == seg.value })
                    is RecordValue -> (seg.value as? StringValue)?.let { cur[it.value] } ?: notFound()
                    else -> type("map")
                }
                else -> throw PathException(PathException.Kind.NOT_SINGULAR, upto, "path $upto uses `[*]` or a projection, which is not allowed here")
            }
        }

        /** The element index of [i] in a sequence of [len], counting negative values from the end. */
        internal fun resolveIndex(i: Long, len: Int): Int? = when {
            i < 0 -> (len + i).takeIf { it >= 0 }?.toInt()
            i < len -> i.toInt()
            else -> null
        }

        /** The kind name of a value, as the spec spells it. */
        @JvmStatic
        fun kindName(v: Value): String = when (v) {
            NullValue -> "null"
            is BoolValue -> "bool"
            is IntValue -> "int"
            is FloatValue -> "float"
            is DecimalValue -> "decimal"
            is RationalValue -> "rational"
            is StringValue -> "string"
            is BytesValue -> "bytes"
            is TimestampValue -> "timestamp"
            is DurationValue -> "duration"
            is ListValue -> "list"
            is TupleValue -> "tuple"
            is SetValue -> "set"
            is RecordValue -> "record"
            is MapValue -> "map"
            is VariantValue -> "variant"
        }
    }
}
