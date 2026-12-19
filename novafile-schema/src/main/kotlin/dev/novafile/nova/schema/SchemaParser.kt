package dev.novafile.nova.schema

import dev.novafile.nova.DecimalValue
import dev.novafile.nova.IntValue
import dev.novafile.nova.NovaException
import dev.novafile.nova.NovaText
import dev.novafile.nova.Rational
import dev.novafile.nova.RationalValue
import dev.novafile.nova.Scalars
import dev.novafile.nova.StringValue
import dev.novafile.nova.Value
import dev.novafile.nova.VariantValue

/** Parser for the line-oriented schema language (§6.1), ported from the reference `novafile-schema`. */
internal class SchemaParser(private val src: String) {
    private val lines = src.lines()
    private var name: String? = null
    private var version: SemVer? = null
    private var root: TypeRef? = null
    private val defs = LinkedHashMap<String, Def>()
    private val imports = ArrayList<Pair<String, SchemaRef>>()
    private var sawNova = false
    private var sawExtension = false

    private fun fail(line: Int, msg: String): Nothing = throw SchemaException(line + 1, msg)

    fun parse(): Schema {
        var i = 0
        while (i < lines.size) {
            val raw = stripComment(lines[i]).trimEnd()
            if (raw.isBlank()) {
                i++
                continue
            }
            if (raw.startsWith(" ")) fail(i, "unexpected indentation")
            try {
                when {
                    raw.startsWith("@nova ") -> {
                        if (name != null || root != null || defs.isNotEmpty() || sawExtension || imports.isNotEmpty() || sawNova) fail(i, "@nova must be the first directive")
                        val v = raw.removePrefix("@nova ").trim()
                        if (v != "0.1" && v != "0.2") fail(i, "this schema requires NOVA $v, but this implementation supports NOVA 0.1 and 0.2")
                        sawNova = true
                        i++
                    }
                    raw.startsWith("@schema ") -> {
                        val r = SchemaRef.parse(raw.removePrefix("@schema ").trim())
                        if (r.fingerprint != null) fail(i, "a schema declares its version, not a fingerprint")
                        name = r.name
                        version = r.version
                        i++
                    }
                    raw.startsWith("@x-") -> {
                        if (defs.isNotEmpty()) fail(i, "extension directives come before the first definition")
                        sawExtension = true
                        i++
                    }
                    raw.startsWith("@import ") -> {
                        if (defs.isNotEmpty() || root != null) fail(i, "@import comes before @root and the first definition")
                        val rest = raw.removePrefix("@import ").trim()
                        val ref = rest.substringBefore(" as ", "")
                        val alias = rest.substringAfter(" as ", "").trim()
                        if (ref.isEmpty()) fail(i, "expected `@import name@version as alias`")
                        if (!Regex("[A-Za-z_][A-Za-z0-9_]*").matches(alias)) fail(i, "import alias \"$alias\" is not an identifier of letters, digits and `_`")
                        if (imports.any { it.first == alias }) fail(i, "duplicate import alias $alias")
                        imports.add(alias to SchemaRef.parse(ref.trim()))
                        i++
                    }
                    raw.startsWith("@root ") -> {
                        root = parseType(raw.removePrefix("@root ").trim())
                        i++
                    }
                    raw.startsWith("type ") -> {
                        val rest = raw.removePrefix("type ")
                        val eq = rest.indexOf('=')
                        if (eq < 0) fail(i, "expected `type Name = T`")
                        pushDef(i, rest.substring(0, eq).trim(), Def.Alias(parseType(rest.substring(eq + 1).trim())))
                        i++
                    }
                    raw.startsWith("enum ") -> i = enumDef(i, raw.removePrefix("enum "))
                    raw.startsWith("record ") -> i = recordDef(i, raw.removePrefix("record "))
                    raw.startsWith("@") -> fail(i, "unknown directive @${raw.drop(1).substringBefore(' ')}")
                    else -> fail(i, "expected `record`, `enum`, `type`, `@schema` or `@root`, found \"$raw\"")
                }
            } catch (e: IllegalArgumentException) {
                fail(i, e.message ?: "invalid schema")
            }
        }
        val imported = LinkedHashMap<String, Def>()
        val importRefs = ArrayList<Pair<String, String>>()
        for ((alias, ref) in imports) {
            if (alias in defs) throw SchemaException(0, "import alias $alias is also a definition name")
            val dep = StdLibrary.find(ref) ?: throw SchemaException(0, "@import $ref: only the bundled ${StdLibrary.NAME} is available")
            val fp = dep.fingerprint()
            if (ref.fingerprint != null && ref.fingerprint != fp) {
                throw SchemaException(0, "@import $ref: fingerprint mismatch: the import pins #${ref.fingerprint}, the schema is #$fp")
            }
            for ((n, d) in dep.defs + dep.imported) imported["$alias.$n"] = qualify(d, alias)
            importRefs.add(alias to SchemaRef(ref.name, ref.version, fp).toString())
        }
        val schema = Schema(name, version?.toString(), root, defs, imported, importRefs)
        SchemaChecks.check(schema)
        return schema
    }

    private fun enumDef(start: Int, rest: String): Int {
        val eq = rest.indexOf('=')
        if (eq >= 0) {
            val head = defHead(rest.substring(0, eq))
            if (head.open || head.rules.isNotEmpty()) throw IllegalArgumentException("@open and record rules apply to records, not enums")
            val vs = ArrayList<VariantDef>()
            for (alt in splitTop(rest.substring(eq + 1), '|')) pushVariant(vs, parseVariant(alt.trim()))
            pushDef(start, head.name, Def.Enum(vs, head.classification))
            return start + 1
        }
        if (!rest.endsWith(":")) throw IllegalArgumentException("expected `enum Name:` or `enum Name = a | b`")
        val head = defHead(rest.dropLast(1))
        if (head.open || head.rules.isNotEmpty()) throw IllegalArgumentException("@open and record rules apply to records, not enums")
        var i = start + 1
        val vs = ArrayList<VariantDef>()
        while (i < lines.size) {
            val l = stripComment(lines[i]).trimEnd()
            if (l.isBlank()) {
                i++
                continue
            }
            if (!l.startsWith("  ")) break
            try {
                pushVariant(vs, parseVariant(l.trim()))
            } catch (e: IllegalArgumentException) {
                fail(i, e.message ?: "invalid variant")
            }
            i++
        }
        if (vs.isEmpty()) fail(i - 1, "enum ${head.name} has no variants")
        pushDef(start, head.name, Def.Enum(vs, head.classification))
        return i
    }

    private fun recordDef(start: Int, rest: String): Int {
        if (!rest.endsWith(":")) throw IllegalArgumentException("expected `record Name:`")
        val head = defHead(rest.dropLast(1))
        var i = start + 1
        val fields = ArrayList<FieldDef>()
        while (i < lines.size) {
            val l = stripComment(lines[i]).trimEnd()
            if (l.isBlank()) {
                i++
                continue
            }
            if (!l.startsWith("  ")) break
            val body = l.substring(2)
            if (body.startsWith(" ")) fail(i, "fields are indented exactly 2 spaces")
            try {
                val f = parseField(body)
                if (fields.any { it.name == f.name }) throw IllegalArgumentException("duplicate field \"${f.name}\"")
                if (f.id != null && fields.any { it.id == f.id }) throw IllegalArgumentException("duplicate field id ${f.id}")
                fields.add(f)
            } catch (e: IllegalArgumentException) {
                fail(i, e.message ?: "invalid field")
            }
            i++
        }
        val record = Def.Record(fields, head.open, head.rules, head.classification)
        try {
            checkRules(head.name, record)
        } catch (e: IllegalArgumentException) {
            fail(start, e.message ?: "invalid record rule")
        }
        pushDef(start, head.name, record)
        return i
    }

    private class DefHead(val name: String, val open: Boolean, val rules: List<RecordRule>, val classification: Classification?)

    private fun defHead(text: String): DefHead {
        val head = text.trim()
        val end = head.indexOfFirst(Char::isWhitespace).let { if (it < 0) head.length else it }
        val name = head.substring(0, end)
        require(name.isNotEmpty()) { "expected a definition name" }
        var open = false
        var classification: Classification? = null
        val rules = ArrayList<RecordRule>()
        var rest = head.substring(end).trimStart()
        while (rest.isNotEmpty()) {
            require(rest.startsWith("@")) { "unexpected \"$rest\" after definition name $name" }
            val attr = rest.drop(1)
            val wordEnd = attr.indexOfFirst { !(it.isLetterOrDigit() || it == '_') }.let { if (it < 0) attr.length else it }
            val word = attr.substring(0, wordEnd)
            var after = attr.substring(wordEnd)
            var arg: String? = null
            if (after.startsWith("(")) {
                val close = closeParen(after) ?: throw IllegalArgumentException("unclosed @$word(")
                arg = after.substring(1, close)
                after = after.substring(close + 1)
            }
            when {
                word == "open" && arg == null && !open -> open = true
                Classification.of(word) != null && arg == null -> {
                    require(classification == null) { "a definition has at most one class" }
                    classification = Classification.of(word)
                }
                RuleKind.of(word) != null && arg != null -> rules.add(RecordRule(RuleKind.of(word)!!, arg.split(',').map { it.trim() }))
                else -> throw IllegalArgumentException("unexpected @$word after definition name $name")
            }
            require(after.isEmpty() || after[0].isWhitespace()) { "unexpected \"$after\" after @$word" }
            rest = after.trimStart()
        }
        return DefHead(name, open, rules, classification)
    }

    private fun checkRules(name: String, r: Def.Record) {
        for (rule in r.rules) {
            require(rule.fields.size >= 2) { "$name $rule: a record rule names at least two fields" }
            rule.fields.forEachIndexed { i, f ->
                require(f !in rule.fields.subList(0, i)) { "$name $rule: field $f is named twice" }
                require(Scalars.isIdent(f)) { "$name $rule: \"$f\" is not a field name without quotes" }
                val fd = r.field(f) ?: throw IllegalArgumentException("$name $rule: no field \"$f\"")
                require(fd.optional && fd.default == null && !fd.key) { "$name $rule: field $f must be optional (`$f?:`), without a default or @key" }
            }
        }
    }

    private fun pushDef(line: Int, name: String, d: Def) {
        if (name.isEmpty() || name[0] !in 'A'..'Z' || !name.all { it.isLetterOrDigit() && it.code < 0x80 || it == '_' }) {
            fail(line, "type names start with an uppercase letter: \"$name\"")
        }
        if (name in defs) fail(line, "duplicate definition $name")
        defs[name] = d
    }

    private fun parseVariant(text: String): VariantDef {
        var s = text
        var id: Int? = null
        val at = s.lastIndexOf("@id(")
        if (at > 0 && s[at - 1] == ' ' && s.endsWith(")") && ')' !in s.substring(at + 4, s.length - 1)) {
            val n = s.substring(at + 4, s.length - 1).trim()
            id = n.toIntOrNull() ?: throw IllegalArgumentException("invalid @id($n)")
            s = s.substring(0, at).trimEnd()
        }
        val name: String
        val rest: String
        if (s.startsWith("\"")) {
            val end = quotedEnd(s) ?: throw IllegalArgumentException("unterminated quoted variant name")
            name = quotedString(s.substring(0, end))
            require(VariantValue.isValidTag(name)) { "invalid variant name: ${Scalars.quote(name)}" }
            rest = s.substring(end)
        } else {
            val p = s.indexOf('(').let { if (it < 0) s.length else it }
            name = checkName(s.substring(0, p).trim())
            rest = s.substring(p)
        }
        val payload = when {
            rest.startsWith("(") -> {
                require(rest.endsWith(")")) { "expected `)` after variant payload" }
                parseType(rest.substring(1, rest.length - 1))
            }
            rest.isBlank() -> null
            else -> throw IllegalArgumentException("unexpected \"${rest.trim()}\" after variant \"$name\"")
        }
        return VariantDef(name, payload, id)
    }

    private fun pushVariant(vs: MutableList<VariantDef>, v: VariantDef) {
        vs.firstOrNull()?.let { require((it.id != null) == (v.id != null)) { "variant \"${v.name}\": either every variant of an enum has @id or none does" } }
        v.id?.let { id ->
            require(id != 0) { "variant \"${v.name}\": @id(0) is not allowed; variant ids start at 1" }
            require(vs.none { it.id == id }) { "duplicate variant id $id" }
        }
        require(vs.none { it.name == v.name }) { "duplicate variant \"${v.name}\"" }
        vs.add(v)
    }

    private fun parseField(body: String): FieldDef {
        val name: String
        var rest: String
        if (body.startsWith("\"")) {
            val end = quotedEnd(body) ?: throw IllegalArgumentException("unterminated quoted field name")
            name = quotedString(body.substring(0, end))
            rest = body.substring(end)
        } else {
            val p = body.indexOfFirst { it == '?' || it == ':' }
            require(p >= 0) { "expected `name: type`" }
            name = checkName(body.substring(0, p).trim())
            rest = body.substring(p)
        }
        val optional = rest.startsWith("?")
        if (optional) rest = rest.substring(1)
        require(rest.startsWith(":")) { "expected `name: type`" }
        val tp = TypeParser(rest.substring(1))
        val (type, attrs) = tp.union()
        var key = false
        var id: Int? = null
        var deprecated = false
        for ((a, arg) in attrs) {
            when (a) {
                "key" -> key = true
                "deprecated" -> deprecated = true
                "id" -> id = arg.trim().toIntOrNull()?.takeIf { it >= 1 } ?: throw IllegalArgumentException("invalid @id($arg)")
                else -> throw IllegalArgumentException("@$a is not valid on a field")
            }
        }
        val after = tp.rest().trimStart()
        var default: Value? = null
        if (after.startsWith("=")) {
            val text = after.substring(1).trim()
            default = try {
                val (v, n) = NovaText.parseFlowPrefix(text)
                require(text.substring(n).isBlank()) { "invalid default: unexpected content after value" }
                v
            } catch (e: NovaException) {
                throw IllegalArgumentException("invalid default: ${e.reason}")
            }
        } else {
            require(after.isEmpty()) { "unexpected \"$after\" in field definition" }
        }
        require(!key || (!optional && !type.nullable)) { "@key fields must be required and non-null" }
        require(!key || Scalars.isIdent(name)) { "field ${Scalars.quote(name)}: @key needs an identifier name, since keyed selectors name it bare" }
        return FieldDef(name, type, optional, default, key, id, deprecated)
    }

    companion object {
        fun parseType(s: String): TypeRef {
            val p = TypeParser(s)
            val (t, attrs) = p.union()
            attrs.firstOrNull()?.let { throw IllegalArgumentException("@${it.first} is only valid on record fields") }
            require(p.rest().isBlank()) { "unexpected \"${p.rest().trim()}\" after type" }
            return t
        }

        fun checkName(n: String): String {
            require(Scalars.isIdent(n)) { "invalid name \"$n\"" }
            return n
        }

        /** Strip a `#` comment that starts a line or follows a space, outside quotes. */
        fun stripComment(line: String): String {
            var inStr = false
            var i = 0
            while (i < line.length) {
                when (line[i]) {
                    '\\' -> if (inStr) i++
                    '"' -> inStr = !inStr
                    '#' -> if (!inStr && (i == 0 || line[i - 1] == ' ')) return line.substring(0, i)
                }
                i++
            }
            return line
        }

        /** The index just past the quoted string starting [s], or null. */
        fun quotedEnd(s: String): Int? {
            var i = 1
            while (i < s.length && s[i] != '"') i += if (s[i] == '\\') 2 else 1
            return if (i < s.length) i + 1 else null
        }

        fun quotedString(text: String): String = try {
            (NovaText.parse(text) as? StringValue)?.value ?: throw IllegalArgumentException("invalid string $text")
        } catch (e: NovaException) {
            throw IllegalArgumentException("invalid string $text: ${e.reason}")
        }

        /** The index of the `)` closing the `(` at the start of [s], skipping quoted strings. */
        fun closeParen(s: String): Int? {
            var i = 1
            while (i < s.length) {
                when (s[i]) {
                    ')' -> return i
                    '"' -> i += quotedEnd(s.substring(i)) ?: return null
                    else -> i++
                }
            }
            return null
        }

        /** Split at top-level [sep], outside quotes, `()` and `<>`. */
        fun splitTop(s: String, sep: Char): List<String> {
            val out = ArrayList<String>()
            var depth = 0
            var start = 0
            var inStr = false
            var escaped = false
            for ((i, c) in s.withIndex()) {
                if (inStr) {
                    when {
                        escaped -> escaped = false
                        c == '\\' -> escaped = true
                        c == '"' -> inStr = false
                    }
                    continue
                }
                when {
                    c == '"' -> inStr = true
                    c == '(' || c == '<' -> depth++
                    c == ')' || c == '>' -> depth--
                    c == sep && depth == 0 -> {
                        out.add(s.substring(start, i))
                        start = i + 1
                    }
                }
            }
            out.add(s.substring(start))
            return out
        }

        /** Qualify named types inside an imported definition with `alias.`. */
        fun qualify(d: Def, alias: String): Def = when (d) {
            is Def.Alias -> Def.Alias(qualify(d.type, alias))
            is Def.Enum -> d.copy(variants = d.variants.map { it.copy(payload = it.payload?.let { p -> qualify(p, alias) }) })
            is Def.Record -> d.copy(fields = d.fields.map { it.copy(type = qualify(it.type, alias)) })
        }

        private fun qualify(t: TypeRef, alias: String): TypeRef = t.copy(
            kind = when (val k = t.kind) {
                is TypeKind.NamedType -> TypeKind.NamedType("$alias.${k.name}")
                is TypeKind.ListType -> TypeKind.ListType(qualify(k.element, alias))
                is TypeKind.SetType -> TypeKind.SetType(qualify(k.element, alias))
                is TypeKind.MapType -> TypeKind.MapType(qualify(k.key, alias), qualify(k.value, alias))
                is TypeKind.TupleType -> TypeKind.TupleType(k.items.map { qualify(it, alias) })
                is TypeKind.UnionType -> TypeKind.UnionType(k.members.map { qualify(it, alias) })
                else -> k
            },
        )
    }
}

/** Parser for type expressions with their attributes. */
internal class TypeParser(private val s: String) {
    private var i = 0
    private var depth = 0

    fun rest() = s.substring(i)
    private fun peek() = s.getOrNull(i)
    private fun ws() {
        while (peek() == ' ') i++
    }

    private fun eat(c: Char): Boolean {
        ws()
        if (peek() == c) {
            i++
            return true
        }
        return false
    }

    private fun need(c: Char) = require(eat(c)) { "expected `$c` at \"${rest()}\"" }

    private fun ident(): String {
        val st = i
        while (peek()?.let { it.isLetterOrDigit() && it.code < 0x80 || it == '_' } == true) i++
        require(st != i) { "expected a type name at \"${rest()}\"" }
        return s.substring(st, i)
    }

    private fun inner(): TypeRef {
        require(depth < 64) { "type arguments nested deeper than 64 levels" }
        depth++
        val (t, attrs) = try {
            union()
        } finally {
            depth--
        }
        attrs.firstOrNull()?.let { throw IllegalArgumentException("@${it.first} is only valid on record fields") }
        return t
    }

    /** A union of one or more members; field attributes (`@key`, `@id`, `@deprecated`) are returned separately. */
    fun union(): Pair<TypeRef, List<Pair<String, String>>> {
        val members = ArrayList<TypeRef>()
        val fieldAttrs = ArrayList<Pair<String, String>>()
        while (true) {
            var t = ty()
            t = attrs(t, fieldAttrs)
            members.add(t)
            if (!eat('|')) break
        }
        return (if (members.size == 1) members[0] else TypeRef(TypeKind.UnionType(members))) to fieldAttrs
    }

    private fun ty(): TypeRef {
        var t = atom()
        while (true) {
            if (s.startsWith("[]", i)) {
                i += 2
                t = TypeRef(TypeKind.ListType(t))
            } else if (peek() == '?') {
                i++
                t = t.copy(nullable = true)
            } else {
                break
            }
        }
        return t
    }

    private fun atom(): TypeRef {
        ws()
        if (eat('(')) {
            val items = ArrayList<TypeRef>()
            while (true) {
                ws()
                if (eat(')')) break
                items.add(inner())
                if (!eat(',')) {
                    need(')')
                    break
                }
            }
            return TypeRef(TypeKind.TupleType(items))
        }
        if (peek() == '"') {
            val end = SchemaParser.quotedEnd(rest()) ?: throw IllegalArgumentException("unterminated string literal type")
            val lit = SchemaParser.quotedString(rest().substring(0, end))
            i += end
            return TypeRef(TypeKind.LiteralType(lit))
        }
        val kind = when (val name = ident()) {
            "any" -> TypeKind.AnyType
            "null" -> TypeKind.NullType
            "bool" -> TypeKind.BoolType
            "float" -> TypeKind.FloatType
            "decimal" -> TypeKind.DecimalType
            "rational" -> TypeKind.RationalType
            "string" -> TypeKind.StringType
            "bytes" -> TypeKind.BytesType
            "timestamp" -> TypeKind.TimestampType
            "duration" -> TypeKind.DurationType
            "list", "set" -> {
                need('<')
                val t = inner()
                need('>')
                if (name == "list") TypeKind.ListType(t) else TypeKind.SetType(t)
            }
            "map" -> {
                need('<')
                val k = inner()
                need(',')
                val v = inner()
                need('>')
                TypeKind.MapType(k, v)
            }
            else -> IntKind.of(name)?.let { TypeKind.IntType(it) } ?: TypeKind.NamedType(
                if (peek() == '.') {
                    i++
                    "$name.${ident()}"
                } else {
                    name
                },
            )
        }
        return TypeRef(kind)
    }

    private fun attrs(type: TypeRef, fieldAttrs: MutableList<Pair<String, String>>): TypeRef {
        var t = type
        while (true) {
            ws()
            if (peek() != '@') return t
            i++
            val name = ident()
            var arg = ""
            if (peek() == '(') {
                val close = SchemaParser.closeParen(rest()) ?: throw IllegalArgumentException("unclosed attribute argument")
                arg = s.substring(i + 1, i + close)
                i += close + 1
            }
            require(!(t.kind is TypeKind.LiteralType && name in setOf("range", "len", "pattern"))) { "a literal type takes no attributes" }
            t = when (name) {
                "pattern" -> {
                    require(t.kind is TypeKind.StringType || t.kind is TypeKind.NamedType) { "@pattern applies to string, not ${TypeRef(t.kind)}" }
                    require(t.constraints.pattern == null) { "duplicate @pattern" }
                    val p = SchemaParser.quotedString(arg.trim())
                    val compiled = try {
                        IRegexp.compile(p)
                    } catch (e: IllegalArgumentException) {
                        throw IllegalArgumentException("@pattern(${Scalars.quote(p)}): ${e.message}")
                    }
                    t.copy(constraints = t.constraints.copy(pattern = compiled))
                }
                "range" -> {
                    val (lo, hi) = bounds(arg, name)
                    t.copy(constraints = t.constraints.copy(range = bound(lo) to bound(hi)))
                }
                "len" -> {
                    var b = arg
                    var unit = t.constraints.lenUnit
                    if (',' in arg) {
                        b = arg.substringBefore(',')
                        val u = arg.substringAfter(',').trim()
                        unit = LenUnit.of(u) ?: throw IllegalArgumentException("unknown @len unit \"$u\" (scalars, utf8, utf16, graphemes)")
                    }
                    val (lo, hi) = bounds(b, name)
                    fun n(x: String) = x.trim().takeIf { it.isNotEmpty() }?.let { it.toLongOrNull()?.takeIf { v -> v >= 0 } ?: throw IllegalArgumentException("invalid length \"$it\"") }
                    t.copy(constraints = t.constraints.copy(len = n(lo) to n(hi), lenUnit = unit))
                }
                "key", "id", "deprecated" -> {
                    fieldAttrs.add(name to arg)
                    t
                }
                "personal", "secret" -> {
                    require(arg.isEmpty()) { "@$name takes no argument" }
                    t.constraints.classification?.let { throw IllegalArgumentException("@$name: the type already has @${it.className}; a type has at most one class") }
                    t.copy(constraints = t.constraints.copy(classification = Classification.of(name)))
                }
                else -> throw IllegalArgumentException("unknown attribute @$name")
            }
        }
    }

    private fun bounds(arg: String, name: String): Pair<String, String> {
        val p = arg.indexOf("..")
        require(p >= 0) { "@$name expects `lo..hi`" }
        return arg.substring(0, p) to arg.substring(p + 2)
    }

    /** A `@range` bound: an exact integer, rational or decimal literal. */
    private fun bound(text: String): Value? {
        val s = text.trim()
        if (s.isEmpty()) return null
        s.toBigIntegerOrNull()?.let { return IntValue(it) }
        if ('/' in s) return RationalValue(Rational.parse(s))
        return try {
            Scalars.parseDecimal(s)
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("invalid bound \"$s\"")
        }
    }
}
