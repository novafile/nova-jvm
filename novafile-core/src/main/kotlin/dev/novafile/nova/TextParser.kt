package dev.novafile.nova

/** A document directive such as `@schema infrastructure@1.0.0`. */
data class Directive(val name: String, val argument: String)

/** A parsed data document: its directives and its value. */
data class NovaDocument(val directives: List<Directive>, val value: Value)

/**
 * Recursive-descent parser for NOVA data documents (spec §4), ported from the reference
 * implementation's `novafile-text` parser without template support. Positions are UTF-16 indices.
 */
internal class TextParser(private val src: String, start: Int = 0) {
    /** The minor version a `@nova 0.x` directive declared; without one, the newest. */
    private var declaredMinor: Int? = null

    /**
     * If set, the source range (start, end) of every value written inline (on one line: scalars, quoted strings, typed
     * literals, flow collections, variants), keyed by the value object. A value object seen twice (a shared singleton)
     * maps to an empty array: its place is ambiguous.
     */
    var spans: java.util.IdentityHashMap<Value, IntArray>? = null

    private fun <V : Value> span(v: V, start: Int, end: Int): V {
        spans?.let { m -> m[v] = if (m.containsKey(v)) IntArray(0) else intArrayOf(start, end) }
        return v
    }

    private var pos = start
    private var depth = 0
    private var bracketDepth = 0

    private companion object {
        const val MAX_DEPTH = 128
        const val EOF = -1
        const val FLOW_DELIMS = ",[]{}()\""
        val DATA_DIRECTIVES = setOf("nova", "schema", "revision", "scope", "envelope", "mode", "compat", "seal")
    }

    // ------------------------------------------------------------------
    // Cursor helpers
    // ------------------------------------------------------------------

    private fun at(i: Int): Int = if (i in src.indices) src[i].code else EOF
    private fun peek(): Int = at(pos)
    private fun peekAt(n: Int): Int = at(pos + n)
    private fun startsWith(s: String) = src.startsWith(s, pos)
    private fun atEof() = pos >= src.length
    private fun atEol() = peek().let { it == EOF || it == '\n'.code || it == '\r'.code }
    private fun atEolOrComment() = atEol() || peek() == '#'.code
    private fun isWs(c: Int) = c == ' '.code || c == '\t'.code || c == '\n'.code || c == '\r'.code || c == 0x0C
    private fun isDigit(c: Int) = c in '0'.code..'9'.code
    private fun isIdentStart(c: Int) = c != EOF && Scalars.isIdentStart(c.toChar())
    private fun isIdentChar(c: Int) = c != EOF && Scalars.isIdentChar(c.toChar())

    fun error(at: Int, msg: String): NovaException {
        val p = at.coerceIn(0, src.length)
        val before = src.substring(0, p)
        val line = before.count { it == '\n' } + 1
        val col = before.substringAfterLast('\n').codePointCount(0, before.substringAfterLast('\n').length) + 1
        return NovaException(msg, line, col, p)
    }

    private fun fail(msg: String, at: Int = pos): Nothing = throw error(at, msg)

    /** Run [f], turning model constraint violations into errors at [at]. */
    private inline fun <T> checked(at: Int, f: () -> T): T = try {
        f()
    } catch (e: IllegalArgumentException) {
        fail(e.message ?: "invalid value", at)
    }

    private fun expect(c: Char, what: String) {
        if (peek() != c.code) fail("expected $what")
        pos++
    }

    private fun skipComment() {
        while (peek() != EOF && peek() != '\n'.code) pos++
    }

    private fun skipInlineWs() {
        while (peek() == ' '.code || peek() == '\t'.code) pos++
    }

    /** Skip whitespace, newlines and comments (inside brackets). */
    private fun skipWsMulti() {
        while (true) {
            when (peek()) {
                ' '.code, '\t'.code, '\r'.code, '\n'.code -> pos++
                '#'.code -> skipComment()
                else -> return
            }
        }
    }

    /** Consume optional trailing whitespace or comment and the line break. */
    private fun endLine() {
        skipInlineWs()
        if (peek() == '#'.code) skipComment()
        if (peek() == '\r'.code && peekAt(1) == '\n'.code) pos++
        when (peek()) {
            EOF -> {}
            '\n'.code -> pos++
            else -> fail("unexpected content after value")
        }
    }

    /** From a line start, skip blank and comment-only lines. */
    private fun skipBlankLines() {
        while (true) {
            val save = pos
            skipInlineWs()
            if (peek() == '#'.code) skipComment()
            if (peek() == '\r'.code) pos++
            when (peek()) {
                '\n'.code -> pos++
                EOF -> return
                else -> {
                    pos = save
                    return
                }
            }
        }
    }

    /** Indentation (spaces) of the line starting at the cursor, or null at the end of input. */
    private fun lineIndent(): Int? {
        if (atEof()) return null
        var n = 0
        while (at(pos + n) == ' '.code) n++
        if (at(pos + n) == '\t'.code) fail("tabs are not allowed in indentation", pos + n)
        return n
    }

    private fun ident(): String {
        if (!isIdentStart(peek())) fail("expected an identifier")
        val start = pos
        while (isIdentChar(peek())) pos++
        return src.substring(start, pos)
    }

    private inline fun <T> nested(f: () -> T): T {
        depth++
        try {
            if (depth > MAX_DEPTH) fail("nesting depth limit exceeded")
            return f()
        } finally {
            depth--
        }
    }

    // ------------------------------------------------------------------
    // Strings
    // ------------------------------------------------------------------

    private fun quoted(): String {
        val start = pos
        expect('"', "`\"`")
        val sb = StringBuilder()
        while (true) {
            if (atEof()) fail("unterminated string", start)
            val c = src[pos]
            when {
                c == '"' -> {
                    pos++
                    return sb.toString()
                }
                c == '\\' -> {
                    pos++
                    if (atEof()) fail("unterminated string", start)
                    when (val e = src[pos++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        '$' -> sb.append('$')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> sb.appendCodePoint(unicodeEscape())
                        else -> fail("invalid escape \\$e", pos - 2)
                    }
                }
                c.code < 0x20 || c.code == 0x7f -> fail("control character in quoted string; use an escape such as \\n")
                Character.isHighSurrogate(c) && pos + 1 < src.length && Character.isLowSurrogate(src[pos + 1]) -> {
                    sb.append(c).append(src[pos + 1])
                    pos += 2
                }
                Character.isSurrogate(c) -> fail("unpaired surrogate in string")
                else -> {
                    sb.append(c)
                    pos++
                }
            }
        }
    }

    /** The rest of a `\u` escape: `{1-6 hex}` or four hex digits, pairing surrogates. */
    private fun unicodeEscape(): Int {
        if (peek() == '{'.code) {
            pos++
            val s = pos
            while (peek() != EOF && Character.digit(peek(), 16) >= 0) pos++
            val hex = src.substring(s, pos)
            expect('}', "`}` in \\u{...}")
            val cp = if (hex.length in 1..6) hex.toInt(16) else -1
            if (cp < 0 || cp > 0x10FFFF || cp in 0xD800..0xDFFF) fail("invalid \\u{...} escape", s)
            return cp
        }
        fun read4(): Int {
            if (pos + 4 > src.length || !src.substring(pos, pos + 4).all { Character.digit(it, 16) >= 0 }) fail("invalid \\u escape")
            return src.substring(pos, pos + 4).toInt(16).also { pos += 4 }
        }
        val hi = read4()
        if (hi in 0xD800 until 0xDC00) {
            if (startsWith("\\u")) {
                pos += 2
                val lo = read4()
                if (lo in 0xDC00 until 0xE000) return 0x10000 + ((hi - 0xD800) shl 10) + (lo - 0xDC00)
            }
            fail("unpaired surrogate in \\u escape")
        }
        if (hi in 0xDC00 until 0xE000) fail("invalid \\u escape")
        return hi
    }

    // ------------------------------------------------------------------
    // Flow values
    // ------------------------------------------------------------------

    /** The whole source as one flow value, with only whitespace and comments around it (NOVA Lines value mode). */
    fun flowLine(): Value {
        skipWsMulti()
        val v = flow()
        skipWsMulti()
        if (!atEof()) fail("unexpected content after value")
        return v
    }

    /** The whole source as one table row; an empty cell is null (§4.9). */
    fun rowLine(): List<Value?> {
        val cells = rowCells()
        endLine()
        if (!atEof()) fail("a table row must fit on one line")
        return cells
    }

    /** The whole source as a column spec `{c1, name{…}, ..}` (proposal 0002 §4.2). */
    fun columnsLine(): List<Column> {
        skipInlineWs()
        val cols = columnSpecs()
        endLine()
        if (!atEof()) fail("unexpected content after the column spec")
        return cols
    }

    private fun columnSpecs(): List<Column> {
        val start = pos
        expect('{', "`{` to start the column list")
        val cols = ArrayList<Column>()
        while (true) {
            skipInlineWs()
            if (startsWith("..")) {
                pos += 2
                cols.add(Column.Rest)
            } else {
                val name = key()
                cols.add(if (peek() == '{'.code) Column.Nested(name, nested { columnSpecs() }) else Column.Field(name))
            }
            skipInlineWs()
            when (peek()) {
                ','.code -> pos++
                '}'.code -> {
                    pos++
                    break
                }
                else -> fail("expected `,` or `}` in column spec")
            }
        }
        checked(start) { Column.validate(cols) }
        return cols
    }

    /** One flow value at the parser's start, and the offset just past it. */
    fun flowPrefix(): Pair<Value, Int> = flow() to pos

    /** One quoted string at the parser's start, and the offset just past it. */
    fun quotedPrefix(): Pair<String, Int> = quoted() to pos

    fun flow(): Value {
        val start = pos
        return span(flowValue(), start, pos)
    }

    private fun flowValue(): Value = nested {
        when (peek()) {
            EOF -> fail("expected a value")
            '"'.code -> StringValue(quoted())
            '['.code -> bracketed {
                pos++
                ListValue(flowItems(']'))
            }
            '{'.code -> bracketed {
                pos++
                flowRecord()
            }
            '('.code -> bracketed {
                pos++
                flowTuple()
            }
            '@'.code -> bracketed { typed() }
            '!'.code -> variantFlow()
            '$'.code -> fail("`$` is reserved for template references; quote the string or add @template")
            else -> word()
        }
    }

    /**
     * Parse a bracketed flow value. For the outermost bracket, continuation lines must be indented
     * deeper than the starting line (closing brackets and comment lines excepted, §4.7).
     */
    private inline fun bracketed(f: () -> Value): Value {
        val outer = bracketDepth == 0
        val start = pos
        bracketDepth++
        val v = try {
            f()
        } finally {
            bracketDepth--
        }
        if (outer) {
            val ls = src.lastIndexOf('\n', start - 1) + 1
            var base = 0
            while (at(ls + base) == ' '.code) base++
            var line = src.indexOf('\n', start).let { if (it < 0 || it >= pos) -1 else it + 1 }
            while (line in 0 until pos) {
                val end = src.indexOf('\n', line).let { if (it < 0) src.length else it }
                var ind = 0
                while (at(line + ind) == ' '.code) ind++
                val first = src.substring(line, end).trimStart().firstOrNull()
                if (first != null && first !in "#]})\r" && ind <= base) {
                    fail("continuation lines of a multi-line value must be indented deeper than the line it starts on", line + ind)
                }
                line = if (end < src.length) end + 1 else -1
            }
        }
        return v
    }

    private fun flowItems(close: Char): List<Value> {
        val items = ArrayList<Value>()
        while (true) {
            skipWsMulti()
            if (peek() == close.code) {
                pos++
                return items
            }
            if (startsWith("...")) fail("`...` spreads require @template")
            items.add(flow())
            skipWsMulti()
            when (peek()) {
                ','.code -> pos++
                close.code -> {
                    pos++
                    return items
                }
                else -> fail("expected `,` or `$close`")
            }
        }
    }

    private fun key(): String = when {
        peek() == '"'.code -> quoted()
        isIdentStart(peek()) -> ident()
        else -> fail("expected a key (identifier or quoted string)")
    }

    private fun flowRecord(): Value {
        val fields = LinkedHashMap<String, Value>()
        while (true) {
            skipWsMulti()
            if (peek() == '}'.code) {
                pos++
                return RecordValue(fields)
            }
            if (startsWith("...")) fail("`...` spreads require @template")
            val kpos = pos
            val k = key()
            skipWsMulti()
            expect(':', "`:` after key")
            skipWsMulti()
            val v = flow()
            if (fields.put(k, v) != null) fail("duplicate key ${Scalars.quote(k)}", kpos)
            skipWsMulti()
            when (peek()) {
                ','.code -> pos++
                '}'.code -> {
                    pos++
                    return RecordValue(fields)
                }
                else -> fail("expected `,` or `}`")
            }
        }
    }

    private fun flowTuple(): Value {
        val open = pos - 1
        val items = ArrayList<Value>()
        var commas = 0
        while (true) {
            skipWsMulti()
            if (peek() == ')'.code) {
                pos++
                break
            }
            items.add(flow())
            skipWsMulti()
            when (peek()) {
                ','.code -> {
                    pos++
                    commas++
                }
                ')'.code -> {
                    pos++
                    break
                }
                ':'.code -> fail("expected `,` or `)`; `(…)` is a tuple of values, write a record as `{x: 1}` or as a block")
                else -> fail("expected `,` or `)`")
            }
        }
        if (items.size == 1 && commas == 0) fail("`(x)` is not a tuple; write `(x,)` for a 1-tuple", open)
        return TupleValue(items)
    }

    /** `@set[...]`, `@map{...}` or a scalar `@name("arg")`. */
    private fun typed(): Value {
        val start = pos
        pos++
        return when (val name = ident()) {
            "set" -> {
                expect('[', "`[` after @set")
                val items = flowItems(']')
                checked(start) { SetValue(items) }
            }
            "map" -> {
                expect('{', "`{` after @map")
                val entries = ArrayList<Pair<Value, Value>>()
                while (true) {
                    skipWsMulti()
                    if (peek() == '}'.code) {
                        pos++
                        break
                    }
                    val k = flow()
                    skipWsMulti()
                    if (!startsWith("=>")) fail("expected `=>` in @map entry")
                    pos += 2
                    skipWsMulti()
                    entries.add(k to flow())
                    skipWsMulti()
                    when (peek()) {
                        ','.code -> pos++
                        '}'.code -> {
                            pos++
                            break
                        }
                        else -> fail("expected `,` or `}`")
                    }
                }
                checked(start) { MapValue(entries) }
            }
            else -> {
                expect('(', "`(` after @$name")
                skipWsMulti()
                val arg = quoted()
                skipWsMulti()
                expect(')', "`)`")
                if (name == "sealed" || name == "file" || name == "env") requireSealedVersion("@$name", start)
                checked(start) { Scalars.typedLiteral(name, arg) }
            }
        }
    }

    /** `!tag` with an optional `(payload)`. */
    /** `!tag` with an optional `(payload)` directly after the tag; the tag is an identifier or a quoted string (§4.7). */
    private fun variantFlow(): Value {
        pos++
        val tagPos = pos
        val tag = if (peek() == '"'.code) quoted() else ident()
        // Only the literals write reserved tags: `@sealed("…")`, never `!"@sealed"(…)`.
        if (tag.startsWith("@")) fail(VariantValue.reservedTag(tag), tagPos)
        var payload: Value? = null
        if (peek() == '('.code) {
            pos++
            skipWsMulti()
            payload = flow()
            skipWsMulti()
            expect(')', "`)` after variant payload")
        }
        return checked(tagPos) { VariantValue(tag, payload) }
    }

    /** A bare flow word; `:` ends it only before whitespace, a delimiter or the end of input. */
    private fun word(): Value {
        val start = pos
        while (true) {
            val c = peek()
            if (c == EOF || isWs(c) || c.toChar() in FLOW_DELIMS) break
            if (c == ':'.code) {
                val n = peekAt(1)
                if (n == EOF || isWs(n) || n.toChar() in FLOW_DELIMS) break
            }
            pos++
        }
        val tok = src.substring(start, pos)
        if (tok.isEmpty()) fail("expected a value")
        if (tok[0] in Scalars.RESERVED_START || tok.startsWith("...")) fail("unexpected `${tok[0]}`; quote the string", start)
        return checked(start) { Scalars.classify(tok) }
    }

    // ------------------------------------------------------------------
    // Block structure
    // ------------------------------------------------------------------

    /** Whether the cursor is at `key:` or `key[N]{..}:` followed by whitespace, a comment or the end of line. */
    private fun looksLikeKey(): Boolean {
        fun skipQuoted(from: Int): Int? {
            var p = from + 1
            while (true) {
                when (at(p)) {
                    EOF, '\n'.code -> return null
                    '\\'.code -> p += 2
                    '"'.code -> return p + 1
                    else -> p++
                }
            }
        }
        var p = pos
        when {
            at(p) == '"'.code -> p = skipQuoted(p) ?: return false
            isIdentStart(at(p)) -> while (isIdentChar(at(p))) p++
            else -> return false
        }
        if (at(p) == '['.code && (isDigit(at(p + 1)) || src.startsWith("]{", p + 1))) {
            while (at(p) != EOF && at(p) != '\n'.code && at(p) != '}'.code) {
                p = if (at(p) == '"'.code) skipQuoted(p) ?: return false else p + 1
            }
            if (at(p) == '}'.code) p++
        }
        return at(p) == ':'.code && at(p + 1).let { it == EOF || it == ' '.code || it == '\t'.code || it == '\r'.code || it == '\n'.code || it == '#'.code }
    }

    private fun isListMarker() = peek() == '-'.code && peekAt(1).let { it == EOF || it == ' '.code || it == '\t'.code || it == '\r'.code || it == '\n'.code }

    /** Whether the block at the cursor is a list (`- ` items or a table) rather than a record. */
    /** The lines from [start] on, without their line breaks; scanned by index so the rest of the source is not copied. */
    private fun linesFrom(start: Int): Sequence<String> = sequence {
        var i = start
        while (i < src.length) {
            val e = src.indexOf('\n', i).let { if (it < 0) src.length else it }
            yield(src.substring(i, e).removeSuffix("\r"))
            i = e + 1
        }
    }

    private fun blockIsList(): Boolean {
        for (line in linesFrom(pos)) {
            val t = line.trimStart()
            if (t.isEmpty() || t.startsWith("#")) continue
            return Scalars.startsListItem(t) || (t.startsWith("[") && t.length > 1 && t[1].isDigit())
        }
        return false
    }

    private fun nestedBlock(indent: Int, what: String): Value {
        skipBlankLines()
        val i = lineIndent()
        when {
            i == indent -> {}
            i != null && i > indent -> fail("indentation must be exactly $indent spaces (2 deeper than the parent)", pos + i)
            else -> fail("expected an indented block for $what; write `null`, `{}` or `[]` explicitly")
        }
        return nested { if (blockIsList()) ListValue(blockList(indent)) else RecordValue(blockRecord(indent, false)) }
    }

    /** Move to the next line of this block, or return false if the block has ended. */
    private fun nextBlockLine(indent: Int): Boolean {
        skipBlankLines()
        val i = lineIndent() ?: return false
        if (i < indent) return false
        if (i > indent) {
            fail(
                "unexpected indentation; entries of this block start at column ${indent + 1}, and a value cannot " +
                    "continue on the next line (use a flow value `[…]`/`{…}` or a `|` block string)",
                pos + i,
            )
        }
        pos += i
        return true
    }

    private fun blockRecord(indent: Int, inlineFirst: Boolean): LinkedHashMap<String, Value> {
        val fields = LinkedHashMap<String, Value>()
        var first = inlineFirst
        while (true) {
            val lineStart = pos
            if (!first && !nextBlockLine(indent)) break
            first = false
            if (isListMarker()) {
                pos = lineStart
                break
            }
            if (startsWith("...")) fail("`...` spreads require @template")
            if (!looksLikeKey()) fail("expected `key: value`")
            val kpos = pos
            val k = key()
            val v = if (peek() == '['.code) {
                table(indent + 2)
            } else {
                expect(':', "`:` after key")
                blockValue(indent)
            }
            if (fields.put(k, v) != null) fail("duplicate key ${Scalars.quote(k)}", kpos)
        }
        return fields
    }

    private fun blockList(indent: Int): List<Value> {
        val items = ArrayList<Value>()
        while (nextBlockLine(indent)) {
            if (startsWith("...")) fail("`...` spreads require @template")
            if (!isListMarker()) fail("expected a list item `- ...`")
            pos++
            skipInlineWs()
            if (isListMarker()) fail("nested list items must start on their own line (`-` then an indented block) or use [flow]")
            items.add(if (looksLikeKey()) RecordValue(blockRecord(indent + 2, true)) else blockValue(indent))
        }
        return items
    }

    /** The value after `key:` or `- ` whose line has [parent] indentation. */
    private fun blockValue(parent: Int): Value {
        skipInlineWs()
        if (atEolOrComment()) {
            endLine()
            return nestedBlock(parent + 2, "this key")
        }
        return when (peek()) {
            '|'.code -> blockString(parent)
            '!'.code -> {
                val start = pos
                val v = span(variantFlow() as VariantValue, start, pos)
                if (v.payload == null) {
                    skipInlineWs()
                    if (atEolOrComment()) {
                        endLine()
                        // A block payload follows if the next content is indented deeper.
                        val save = pos
                        skipBlankLines()
                        val i = lineIndent()
                        if (i != null && i > parent) return VariantValue(v.tag, nestedBlock(parent + 2, "the variant payload"))
                        pos = save
                        return v
                    }
                }
                endLine()
                v
            }
            '"'.code, '['.code, '{'.code, '('.code, '@'.code, '$'.code -> flow().also { endLine() }
            else -> plainScalar()
        }
    }

    /** An unquoted scalar up to the end of the line or a ` #` comment, rejecting ambiguous text (§4.4). */
    private fun plainScalar(): Value {
        val start = pos
        val lineEnd = src.indexOf('\n', start).let { if (it < 0) src.length else it }
        val line = src.substring(start, lineEnd)
        var cut = line.length
        for (i in 1 until line.length) {
            if (line[i] == '#' && (line[i - 1] == ' ' || line[i - 1] == '\t')) {
                cut = i
                break
            }
        }
        val text = line.substring(0, cut).trimEnd(' ', '\t', '\r')
        val first = text[0]
        if (first in Scalars.RESERVED_START) fail("a plain value cannot start with `$first`; quote the string")
        if (text.startsWith("...")) fail("a plain value cannot start with `...`; quote the string")
        if (Scalars.startsListItem(text)) fail("`- ` starts a list item, which must be on its own line; quote the string")
        val colon = text.indexOf(": ")
        if (colon >= 0) fail("`: ` inside a plain value is ambiguous; quote the string", start + colon)
        if (text.endsWith(':')) fail("a plain value cannot end with `:`; quote the string")
        if (text.any { Character.isISOControl(it) && it != '\t' }) fail("control character in plain value")
        val v = span(checked(start) { Scalars.classify(text) }, start, start + text.length)
        pos = lineEnd
        if (peek() == '\n'.code) pos++
        return v
    }

    /** A `|` (keep one final newline) or `|-` (strip it) block string indented [parent] + 2. */
    private fun blockString(parent: Int): Value {
        pos++
        val strip = peek() == '-'.code
        if (strip) pos++
        endLine()
        val indent = parent + 2
        val lines = ArrayList<String>()
        while (!atEof()) {
            val end = src.indexOf('\n', pos).let { if (it < 0) src.length else it }
            val raw = src.substring(pos, end).removeSuffix("\r")
            var spaces = 0
            while (spaces < raw.length && raw[spaces] == ' ') spaces++
            if (spaces == raw.length) {
                lines.add(if (spaces >= indent) raw.substring(indent) else "")
            } else if (spaces < indent) {
                if (raw[spaces] == '\t') fail("tabs are not allowed in indentation")
                break
            } else {
                lines.add(raw.substring(indent))
            }
            pos = minOf(end + 1, src.length)
        }
        while (lines.isNotEmpty() && lines.last().isEmpty()) lines.removeAt(lines.size - 1)
        val s = lines.joinToString("\n") + if (!strip && lines.isNotEmpty()) "\n" else ""
        return checked(pos) { StringValue(s) }
    }

    // ------------------------------------------------------------------
    // Tables
    // ------------------------------------------------------------------

    private fun table(indent: Int): Value {
        expect('[', "`[`")
        val countAt = pos
        while (isDigit(peek())) pos++
        val countText = src.substring(countAt, pos)
        expect(']', "`]` after row count")
        expect('{', "`{` to start the column list")
        val fields = LinkedHashSet<String>()
        while (true) {
            skipInlineWs()
            val fpos = pos
            val f = key()
            if (!fields.add(f)) fail("duplicate column ${Scalars.quote(f)}", fpos)
            skipInlineWs()
            when (peek()) {
                ','.code -> pos++
                '}'.code -> {
                    pos++
                    break
                }
                else -> fail("expected `,` or `}` in table header")
            }
        }
        expect(':', "`:` after table header")
        endLine()
        val found = countRows(indent)
        if (countText.isEmpty()) fail("table header needs a row count, found $found; write [$found]", countAt)
        val n = countText.toIntOrNull() ?: fail("row count is out of range", countAt)
        val wrongCount = { error(countAt, "table header declares $n rows, but $found follow; write [$found]") }
        val rows = ArrayList<Value>(minOf(n, src.length))
        for (r in 0 until n) {
            skipBlankLines()
            val i = lineIndent()
            when {
                i == indent -> pos += i
                found < n -> throw wrongCount()
                else -> fail("table declares $n rows but only $r were found (rows are indented $indent spaces)")
            }
            val cells = rowCells()
            endLine()
            if (cells.size != fields.size) fail("table row has ${cells.size} cells; the header declares ${fields.size}")
            val record = LinkedHashMap<String, Value>()
            fields.forEachIndexed { j, f -> cells[j]?.let { record[f] = it } }
            rows.add(RecordValue(record))
        }
        val save = pos
        skipBlankLines()
        val i = lineIndent()
        if (i != null && i >= indent) {
            if (found > n) throw wrongCount()
            fail("table declares $n rows but more follow")
        }
        pos = save
        return ListValue(rows)
    }

    /** Rows at exactly [indent] from the cursor on, up to the first less-indented content line. */
    private fun countRows(indent: Int): Int = linesFrom(pos)
        .filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
        .map { it.length - it.trimStart(' ').length }
        .takeWhile { it >= indent }
        .count { it == indent }

    /** The cells of one row; an empty cell, including a trailing one, is null (§4.9). */
    private fun rowCells(): List<Value?> {
        val cells = ArrayList<Value?>()
        while (true) {
            skipInlineWs()
            if (peek() == ','.code) {
                cells.add(null)
                pos++
                continue
            }
            if (atEolOrComment()) {
                if (cells.isNotEmpty()) cells.add(null)
                break
            }
            cells.add(flow())
            skipInlineWs()
            when {
                peek() == ','.code -> pos++
                atEolOrComment() -> break
                else -> fail("expected `,` between table cells")
            }
        }
        return cells
    }

    // ------------------------------------------------------------------
    // Documents
    // ------------------------------------------------------------------

    private fun directiveAhead(): Boolean {
        if (peek() != '@'.code) return false
        var n = 0
        while (isIdentChar(at(pos + 1 + n))) n++
        return n > 0 && at(pos + 1 + n).let { it == EOF || it == ' '.code || it == '\t'.code || it == '\r'.code || it == '\n'.code }
    }

    private fun restOfLineArg(): String {
        val end = src.indexOf('\n', pos).let { if (it < 0) src.length else it }
        val line = src.substring(pos, end)
        var cut = line.length
        for (i in line.indices) {
            if (line[i] == '#' && (i == 0 || line[i - 1] == ' ' || line[i - 1] == '\t')) {
                cut = i
                break
            }
        }
        pos = minOf(end + 1, src.length)
        return line.substring(0, cut).trim()
    }

    fun document(): NovaDocument {
        if (startsWith("﻿")) pos++
        val directives = ArrayList<Directive>()
        while (true) {
            skipBlankLines()
            if (!directiveAhead()) break
            val dpos = pos
            pos++
            val name = ident()
            skipInlineWs()
            when {
                name == "nova" -> {
                    if (directives.isNotEmpty()) fail("@nova must be the first directive", dpos)
                    val arg = restOfLineArg()
                    checkVersion(arg, dpos)
                    declaredMinor = arg.substringAfter('.').toInt()
                    directives.add(Directive(name, arg))
                }
                name in DATA_DIRECTIVES || name.startsWith("x-") -> {
                    if (name == "seal") requireSealedVersion("@seal", dpos)
                    directives.add(Directive(name, restOfLineArg()))
                }
                name == "template" || name == "param" || name == "let" || name == "import" ->
                    fail("this is a @template document; render it first", dpos)
                else -> fail("unknown directive @$name", dpos)
            }
        }
        return NovaDocument(directives, body())
    }

    /**
     * `MAJOR.MINOR` without leading zeros; while the major version is 0, the minor must match exactly (§13.1). NOVA 0.2
     * readers accept 0.1 documents, which must not use what 0.2 added (proposal 0012.10).
     */
    private fun checkVersion(arg: String, at: Int) {
        val parts = arg.split('.')
        val ok = parts.size == 2 && parts.all { it.isNotEmpty() && it.all(Char::isDigit) && !(it.length > 1 && it.startsWith("0")) }
        if (!ok) fail("invalid language version \"$arg\" (expected MAJOR.MINOR, e.g. 0.1)", at)
        if (parts[0] != "0" || (parts[1] != "1" && parts[1] != "2")) {
            fail("this document requires NOVA $arg, but this implementation supports NOVA 0.1 and 0.2", at)
        }
    }

    /** Fails at [at] if the document declared a NOVA version before sealed values and references. */
    private fun requireSealedVersion(what: String, at: Int) {
        if ((declaredMinor ?: 2) < 2) fail("$what needs NOVA 0.2; declare @nova 0.2", at)
    }

    private fun body(): Value {
        skipBlankLines()
        val v = when (val i = lineIndent()) {
            null -> RecordValue.EMPTY
            else -> {
                if (i > 0) fail("the document body must start at column 1", pos + i)
                when {
                    peek() == '['.code && (isDigit(peekAt(1)) || startsWith("[]{")) -> table(2)
                    isListMarker() || looksLikeKey() || startsWith("...") ->
                        if (blockIsList()) ListValue(blockList(0)) else RecordValue(blockRecord(0, false))
                    else -> flow().also { endLine() }
                }
            }
        }
        skipBlankLines()
        if (!atEof()) fail("unexpected content after the document body")
        return v
    }
}
