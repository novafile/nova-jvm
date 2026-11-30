package dev.novafile.nova

/** One patch operation (§7.4). */
sealed interface PatchOp {
    val path: NovaPath

    /** `path: old -> new`: compare-and-swap. */
    data class Replace(override val path: NovaPath, val old: Value, val new: Value) : PatchOp

    /** `= path: value`: insert or replace. */
    data class Set(override val path: NovaPath, val value: Value) : PatchOp

    /** `+ path: value`: insert into a list, set, record or map. */
    data class Add(override val path: NovaPath, val value: Value) : PatchOp

    /** `- path[: old]`: remove, optionally only if the current value equals [old]. */
    data class Remove(override val path: NovaPath, val old: Value? = null) : PatchOp

    /** `? path[: value]`: the path must exist, and equal [value] if given. */
    data class Test(override val path: NovaPath, val value: Value? = null) : PatchOp

    /** The operation as written in a patch document. */
    fun text(): String = when (this) {
        is Replace -> "$path: ${NovaText.flow(old)} -> ${NovaText.flow(new)}"
        is Set -> "= $path: ${NovaText.flow(value)}"
        is Add -> "+ $path: ${NovaText.flow(value)}"
        is Remove -> "- $path" + (old?.let { ": ${NovaText.flow(it)}" } ?: "")
        is Test -> "? $path" + (value?.let { ": ${NovaText.flow(it)}" } ?: "")
    }
}

/** A patch document (§7.4): optional schema reference, base revision and scope, then operations with their lines. */
data class NovaPatchDocument @JvmOverloads constructor(
    val ops: List<PatchOp>,
    val base: String? = null,
    val scope: NovaPath = NovaPath.ROOT,
    val schema: String? = null,
    val lines: List<Int> = ops.indices.map { it + 2 },
) {
    override fun toString(): String = buildString {
        append("@patch")
        schema?.let { append(' ').append(it) }
        append('\n')
        base?.let { append("@base ").append(it).append('\n') }
        if (!scope.isRoot) append("@scope ").append(scope).append('\n')
        ops.forEach { append(it.text()).append('\n') }
    }
}

/** Why a patch was rejected (§7.5). The document is unchanged in every case. */
class PatchException(val kind: Kind, message: String, val op: Int? = null, val line: Int? = null) : RuntimeException(message) {
    enum class Kind { SYNTAX, STALE_BASE, SCOPE, OP_FAILED, INVALID }
}

/** The result of applying a patch: the new document, its revision, and the revision it was applied to. */
data class PatchResult(val value: Value, val revision: String, val base: String)

/** Conditional, atomic patches (§7.4, §7.5). */
object NovaPatch {
    /** Parse a patch document. Throws [PatchException] of kind SYNTAX. */
    @JvmStatic
    fun parse(text: String): NovaPatchDocument = Parser(text).parse()

    /**
     * Apply [patch] to [doc] atomically: the base revision is checked, every path is taken inside the scope,
     * operations run in order on a working copy, and [validate] (for example a schema's) checks the result.
     * Throws [PatchException]; [doc] is never modified.
     */
    @JvmStatic
    @JvmOverloads
    fun apply(doc: Value, patch: NovaPatchDocument, validate: ((Value) -> List<String>)? = null): PatchResult {
        val base = doc.revision()
        patch.base?.let { expected ->
            if (!revisionMatches(base, expected)) throw PatchException(PatchException.Kind.STALE_BASE, "conflict: patch expects base $expected but the document is at $base")
        }
        if (!patch.scope.isRoot) {
            try {
                patch.scope.get(doc)
            } catch (e: PathException) {
                throw PatchException(PatchException.Kind.SCOPE, "scope: ${e.message}")
            }
        }
        var work = doc
        patch.ops.forEachIndexed { i, op ->
            val line = patch.lines.getOrElse(i) { 0 }
            try {
                require(!(!patch.scope.isRoot && op.path.isRoot && op is PatchOp.Remove)) { "cannot remove the scope target itself" }
                work = applyOp(work, patch.scope + op.path, op)
            } catch (e: RuntimeException) {
                if (e !is IllegalArgumentException && e !is PathException) throw e
                throw PatchException(PatchException.Kind.OP_FAILED, "op ${i + 1} (line $line) `${op.text()}`: ${e.message}", i + 1, line)
            }
        }
        validate?.invoke(work)?.takeIf { it.isNotEmpty() }?.let {
            throw PatchException(PatchException.Kind.INVALID, "patched document is invalid:\n  " + it.joinToString("\n  "))
        }
        return PatchResult(work, work.revision(), base)
    }

    /** Apply a patch document given as text. */
    @JvmStatic
    @JvmOverloads
    fun apply(doc: Value, patch: String, validate: ((Value) -> List<String>)? = null): PatchResult = apply(doc, parse(patch), validate)

    /** A revision matches a full revision or a prefix of at least 8 hex digits (§2.13). */
    private fun revisionMatches(actual: String, expected: String): Boolean =
        expected.startsWith("sha256:") && expected.length >= "sha256:".length + 8 && actual.startsWith(expected)

    private fun show(v: Value): String = NovaText.flow(v).let { if (it.length > 60) it.take(57) + "…" else it }

    private fun applyOp(root: Value, path: NovaPath, op: PatchOp): Value {
        val parent = NovaPath(path.segments.dropLast(1))
        val last = path.segments.lastOrNull()
        return when (op) {
            is PatchOp.Test -> {
                val cur = path.get(root)
                op.value?.let { require(cur == it) { "test failed: expected ${show(it)}, found ${show(cur)}" } }
                root
            }
            is PatchOp.Replace -> update(root, path) { cur ->
                require(cur == op.old) { "conflict: expected ${show(op.old)}, found ${show(cur)}" }
                op.new
            }
            is PatchOp.Set -> if (last == null) op.value else update(root, parent) { t ->
                when {
                    t is RecordValue && (last is Segment.Field || (last is Segment.Key && last.value is StringValue)) ->
                        RecordValue(LinkedHashMap(t.fields).apply { put(fieldName(last), op.value) })
                    t is MapValue && (last is Segment.Field || last is Segment.Key || last is Segment.Index) -> {
                        val k = segKey(last)
                        val i = t.entries.indexOfFirst { it.first == k }
                        MapValue(if (i >= 0) t.entries.toMutableList().apply { set(i, k to op.value) } else t.entries + (k to op.value))
                    }
                    else -> update(t, NovaPath(listOf(last))) { op.value }
                }
            }
            is PatchOp.Add -> {
                if (last is Segment.Index) {
                    val l = parent.find(root)
                    if (l is ListValue) {
                        val len = l.items.size
                        val idx = if (last.index == len.toLong()) len else NovaPath.resolveIndex(last.index, len)
                            ?: throw IllegalArgumentException("index ${last.index} is out of bounds for insert (len $len)")
                        return update(root, parent) { ListValue(l.items.toMutableList().apply { add(idx, op.value) }) }
                    }
                }
                when (val t = path.find(root)) {
                    is ListValue -> update(root, path) { ListValue(t.items + op.value) }
                    is SetValue -> {
                        require(t.items.none { it == op.value }) { "set already contains ${show(op.value)}" }
                        update(root, path) { SetValue(t.items + op.value) }
                    }
                    null -> {
                        requireNotNull(last) { "cannot add at the document root" }
                        update(root, parent) { p ->
                            when {
                                p is RecordValue && last is Segment.Field -> RecordValue(LinkedHashMap(p.fields).apply { put(last.name, op.value) })
                                p is MapValue && (last is Segment.Field || last is Segment.Key || last is Segment.Index) -> MapValue(p.entries + (segKey(last) to op.value))
                                else -> throw IllegalArgumentException("cannot add into a ${NovaPath.kindName(p)}")
                            }
                        }
                    }
                    else -> throw IllegalArgumentException("$path already exists; use `=` to replace it")
                }
            }
            is PatchOp.Remove -> {
                op.old?.let { w ->
                    val cur = path.get(root)
                    require(cur == w) { "conflict: expected ${show(w)}, found ${show(cur)}" }
                }
                requireNotNull(last) { "cannot remove the document root" }
                fun notFound(): Nothing = throw PathException(PathException.Kind.NOT_FOUND, path, "path $path not found")
                update(root, parent) { t ->
                    fun unique(idx: List<Int>): Int = when (idx.size) {
                        1 -> idx[0]
                        0 -> notFound()
                        else -> throw PathException(PathException.Kind.AMBIGUOUS, path, "selector $path matches ${idx.size} elements; expected exactly one")
                    }
                    when {
                        t is RecordValue && (last is Segment.Field || (last is Segment.Key && last.value is StringValue)) -> {
                            val k = fieldName(last)
                            if (k !in t.fields) notFound()
                            RecordValue(t.fields - k)
                        }
                        t is ListValue && last is Segment.Index -> {
                            val i = NovaPath.resolveIndex(last.index, t.items.size) ?: notFound()
                            ListValue(t.items.toMutableList().apply { removeAt(i) })
                        }
                        t is ListValue && last is Segment.Match ->
                            ListValue(t.items.toMutableList().apply { removeAt(unique(t.items.indices.filter { (t.items[it] as? RecordValue)?.get(last.field) == last.value })) })
                        t is ListValue && last is Segment.Key ->
                            ListValue(t.items.toMutableList().apply { removeAt(unique(t.items.indices.filter { t.items[it] == last.value })) })
                        t is SetValue && last is Segment.Key -> {
                            val i = t.items.indexOfFirst { it == last.value }.takeIf { it >= 0 } ?: notFound()
                            SetValue(t.items.toMutableList().apply { removeAt(i) })
                        }
                        t is MapValue && (last is Segment.Field || last is Segment.Key || last is Segment.Index) -> {
                            val k = segKey(last)
                            val i = t.entries.indexOfFirst { it.first == k }.takeIf { it >= 0 } ?: notFound()
                            MapValue(t.entries.toMutableList().apply { removeAt(i) })
                        }
                        t is TupleValue -> throw IllegalArgumentException("tuples have a fixed length; elements cannot be removed")
                        else -> throw IllegalArgumentException("cannot remove from a ${NovaPath.kindName(t)}")
                    }
                }
            }
        }
    }

    private fun fieldName(s: Segment) = (s as? Segment.Field)?.name ?: ((s as Segment.Key).value as StringValue).value

    private fun segKey(s: Segment): Value = when (s) {
        is Segment.Field -> StringValue(s.name)
        is Segment.Index -> IntValue(s.index)
        is Segment.Key -> s.value
        else -> throw IllegalStateException("unreachable")
    }

    /** [root] with the value at singular [path] replaced by [f] of it; containers on the way are rebuilt. */
    private fun update(root: Value, path: NovaPath, f: (Value) -> Value): Value = upd(root, path.segments, 0, path, f)

    private fun upd(cur: Value, segs: List<Segment>, i: Int, full: NovaPath, f: (Value) -> Value): Value {
        if (i == segs.size) return f(cur)
        val seg = segs[i]
        val here = NovaPath(full.segments.subList(0, i))
        val upto = NovaPath(full.segments.subList(0, i + 1))
        // `step` resolves the child and raises the path errors; the slot is then found by key or position, not identity.
        val child = NovaPath.step(cur, seg, here, upto)
        val next = upd(child, segs, i + 1, full, f)
        fun index(items: List<Value>): Int = when (seg) {
            is Segment.Index -> NovaPath.resolveIndex(seg.index, items.size)!!
            is Segment.Match -> items.indexOfFirst { (it as? RecordValue)?.get(seg.field) == seg.value }
            is Segment.Key -> items.indexOfFirst { it == seg.value }
            else -> error("unreachable")
        }
        return when (cur) {
            is RecordValue -> RecordValue(LinkedHashMap(cur.fields).apply { put(fieldName(seg), next) })
            is MapValue -> {
                val k = segKey(seg)
                MapValue(cur.entries.map { if (it.first == k) k to next else it })
            }
            is ListValue -> ListValue(cur.items.toMutableList().apply { set(index(cur.items), next) })
            is TupleValue -> TupleValue(cur.items.toMutableList().apply { set(index(cur.items), next) })
            is SetValue -> throw PathException(PathException.Kind.TYPE, here, "at $here: expected map (set elements cannot be modified in place), found set")
            else -> throw PathException(PathException.Kind.TYPE, here, "at $here: expected container, found ${NovaPath.kindName(cur)}")
        }
    }

    /** The patch document parser (§7.4), ported from the reference implementation. */
    private class Parser(private val src: String) {
        private var pos = 0
        private val starts = arrayListOf(0).apply { src.forEachIndexed { i, c -> if (c == '\n') add(i + 1) } }

        private fun lineOf(p: Int) = starts.binarySearch(p).let { if (it >= 0) it + 1 else -it - 1 }
        private fun fail(at: Int, msg: String): Nothing {
            val line = lineOf(at)
            throw PatchException(PatchException.Kind.SYNTAX, "$line:${at - starts[line - 1] + 1}: $msg", line = line)
        }

        private fun peek(): Char? = src.getOrNull(pos)
        private fun skipInlineWs() {
            while (peek() == ' ' || peek() == '\t') pos++
        }

        private fun skipBlankLines() {
            while (pos < src.length) {
                val end = src.indexOf('\n', pos).let { if (it < 0) src.length else it }
                val t = src.substring(pos, end).trim()
                if (t.isEmpty() || t.startsWith("#")) pos = minOf(end + 1, src.length) else return
            }
        }

        private fun endLine() {
            skipInlineWs()
            if (peek() == '#') while (pos < src.length && src[pos] != '\n') pos++
            if (peek() == '\r') pos++
            when (peek()) {
                null -> {}
                '\n' -> pos++
                else -> fail(pos, "unexpected content after value")
            }
        }

        private fun flow(): Value = try {
            val (v, n) = NovaText.parseFlowPrefix(src.substring(pos))
            pos += n
            v
        } catch (e: NovaException) {
            fail(pos + maxOf(e.offset, 0), e.reason)
        }

        fun parse(): NovaPatchDocument {
            var seenHeader = false
            var schema: String? = null
            var base: String? = null
            var scope = NovaPath.ROOT
            val ops = ArrayList<PatchOp>()
            val lines = ArrayList<Int>()
            while (true) {
                skipBlankLines()
                if (pos >= src.length) break
                val start = pos
                val restLine = src.substring(start, src.indexOf('\n', start).let { if (it < 0) src.length else it })
                if (restLine.startsWith("@")) {
                    if (ops.isNotEmpty()) fail(start, "directives must precede operations")
                    val d = restLine.drop(1).substringBefore(" #").trim()
                    val name = d.substringBefore(' ')
                    val arg = d.substringAfter(' ', "").trim()
                    when {
                        name == "patch" -> {
                            seenHeader = true
                            for (tok in arg.split(Regex("\\s+")).filter { it.isNotEmpty() }) {
                                when {
                                    tok.startsWith("sha256:") -> base = tok
                                    schema == null -> schema = tok
                                    else -> fail(start, "unexpected \"$tok\" in @patch")
                                }
                            }
                        }
                        name == "nova" -> {
                            if (seenHeader || base != null || schema != null) fail(start, "@nova must be the first directive")
                            if (arg != "0.1") fail(start, "this patch requires NOVA $arg, but this implementation supports NOVA 0.1")
                        }
                        name == "base" -> base = arg
                        name == "schema" -> schema = arg
                        name == "scope" -> scope = try {
                            NovaPath.parse(arg)
                        } catch (e: IllegalArgumentException) {
                            fail(start, e.message ?: "invalid scope")
                        }
                        name.startsWith("x-") -> {}
                        else -> fail(start, "unknown patch directive @$name")
                    }
                    pos = start + restLine.length
                    endLine()
                    continue
                }
                if (!seenHeader) fail(start, "a patch must start with `@patch`")
                val line = lineOf(start)
                val sigil = peek()?.takeIf { it in "=+-?" && src.getOrNull(pos + 1) == ' ' }
                if (sigil != null) pos += 2
                skipInlineWs()
                val rest = src.substring(pos)
                val (path, n) = if (rest.startsWith(".") && (rest.length == 1 || rest[1] in ": \t\r\n#")) {
                    NovaPath.ROOT to 1
                } else {
                    try {
                        NovaPath.parsePrefix(rest, 0)
                    } catch (e: IllegalArgumentException) {
                        fail(pos, e.message ?: "invalid path")
                    }
                }
                if (!path.isSingular) fail(pos, "patch paths may not use `[*]` or projections")
                pos += n
                skipInlineWs()
                val value = if (peek() == ':') {
                    pos++
                    skipInlineWs()
                    flow()
                } else {
                    null
                }
                val op = when {
                    sigil == null && value != null -> {
                        skipInlineWs()
                        if (!src.startsWith("->", pos)) fail(pos, "expected `-> <new value>`; use `= path: value` for an unconditional set")
                        pos += 2
                        skipInlineWs()
                        PatchOp.Replace(path, value, flow())
                    }
                    sigil == null -> fail(start, "expected `path: old -> new` or an operation (= + - ?)")
                    sigil == '=' && value != null -> PatchOp.Set(path, value)
                    sigil == '+' && value != null -> PatchOp.Add(path, value)
                    sigil == '-' -> PatchOp.Remove(path, value)
                    sigil == '?' -> PatchOp.Test(path, value)
                    else -> fail(start, "`$sigil` requires `: <value>`")
                }
                endLine()
                ops.add(op)
                lines.add(line)
            }
            if (!seenHeader) throw PatchException(PatchException.Kind.SYNTAX, "1:1: a patch must start with `@patch`", line = 1)
            return NovaPatchDocument(ops, base, scope, schema, lines)
        }
    }
}
