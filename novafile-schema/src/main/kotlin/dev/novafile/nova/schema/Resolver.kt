package dev.novafile.nova.schema

import dev.novafile.nova.BoolValue
import dev.novafile.nova.BytesValue
import dev.novafile.nova.DecimalValue
import dev.novafile.nova.DurationValue
import dev.novafile.nova.FloatValue
import dev.novafile.nova.IntValue
import dev.novafile.nova.ListValue
import dev.novafile.nova.MapValue
import dev.novafile.nova.NovaPath
import dev.novafile.nova.NovaText
import dev.novafile.nova.NullValue
import dev.novafile.nova.Numbers
import dev.novafile.nova.Rational
import dev.novafile.nova.RationalValue
import dev.novafile.nova.RecordValue
import dev.novafile.nova.Reference
import dev.novafile.nova.Scalars
import dev.novafile.nova.Segment
import dev.novafile.nova.SetValue
import dev.novafile.nova.StringValue
import dev.novafile.nova.TimestampValue
import dev.novafile.nova.TupleValue
import dev.novafile.nova.Value
import dev.novafile.nova.VariantValue
import java.math.BigInteger

/** A schema violation at a path (§6.4). */
data class Issue(val path: NovaPath, val message: String) {
    override fun toString() = "$path: $message"
}

/** A value that does not satisfy a schema; [issues] lists every violation with its path. */
class SchemaViolationException(val issues: List<Issue>) : RuntimeException(issues.joinToString("\n"))

/**
 * Schema-directed resolution and validation (§6.3, §6.4), ported from the reference implementation.
 * Resolution applies exactly the lossless conversions of §6.3; issues are collected, not thrown.
 */
internal class Resolver(private val schema: Schema, private val pass: Pass) {
    /**
     * How a pass treats defaults and required fields, and how it names list elements. A stable pass names them by
     * their single `@key` field (`[id=api]`), or as `[*]` without one, so that the paths survive inserts and
     * reorders: the associated data of sealed values (proposal 0012).
     */
    enum class Pass(val applyDefaults: Boolean, val partial: Boolean, val stable: Boolean = false) {
        RESOLVE(true, false),
        VALIDATE(false, false),
        PARTIAL(false, true),
        STABLE(false, false, true),
    }

    private val path = ArrayList<Segment>()
    private val issues = ArrayList<Issue>()

    /** The classified values found so far (proposal 0009), in the order their checks finish; a failed union member takes its own back. */
    private val classes = ArrayList<ClassMark>()

    /** The strongest class of the value being checked or of a value containing it; messages then leave the value out. */
    private var inside: Classification? = null

    /** Issues that are `@key` duplicates: they do not decide union membership. */
    private var keyed = 0
    private var depth = 0
    private var fuel = 0L

    fun run(v: Value, t: TypeRef): Pair<Value, List<Issue>> {
        fuel = nodes(v) * 256 + 4096
        val out = check(v, t)
        if (fuel <= 0) issues.add(Issue(NovaPath.ROOT, "resolution needs too much work; union members probably overlap"))
        return out to issues
    }

    /** As [run], with the classified values. */
    fun runClassified(v: Value, t: TypeRef): Triple<Value, List<Issue>, List<ClassMark>> {
        val (out, issues) = run(v, t)
        return Triple(out, issues, classes)
    }

    /** [detail], or `value` inside a classified value: messages must not show it (proposal 0009). */
    private inline fun shown(detail: () -> String): String = if (inside != null) "value" else detail()

    private fun issue(m: String) {
        issues.add(Issue(NovaPath(path.toList()), m))
    }

    private inline fun <T> at(seg: Segment, f: () -> T): T {
        path.add(seg)
        try {
            return f()
        } finally {
            path.removeAt(path.size - 1)
        }
    }

    private fun check(v: Value, t: TypeRef): Value {
        if (depth == MAX_DEPTH) {
            issue("resolution nests deeper than $MAX_DEPTH levels")
            return v
        }
        depth++
        val cls = schema.nodeClass(t)
        val outer = inside
        inside = Classification.max(outer, cls)
        try {
            return checkAt(v, t)
        } finally {
            inside = outer
            depth--
            if (cls != null) classes.add(ClassMark(NovaPath(path.toList()), cls))
        }
    }

    private fun checkAt(v: Value, t: TypeRef): Value {
        if (fuel <= 0) return v
        fuel--
        // A sealed value (proposal 0012) stands for any value of a classified type; its shape is checked when it is
        // unsealed. A union that is not classified itself gives it to its first classified member.
        val union = schema.deref(t).first.kind is TypeKind.UnionType
        if (v.asSealed() != null && (inside != null || !union)) {
            if (inside == null) issue(SEALED_UNCLASSIFIED)
            return v
        }
        // A reference (proposal 0013) stands for a value fetched at load time, checked then. `@env` may stand
        // anywhere; `@file`, like a sealed value, only for a classified type.
        v.asReference()?.let { r ->
            val file = r is Reference.File
            if (!file || inside != null || !union) {
                if (file && inside == null) issue(FILE_UNCLASSIFIED)
                return v
            }
        }
        if (v == NullValue && (t.nullable || t.kind == TypeKind.NullType || t.kind == TypeKind.AnyType)) return v
        val (rt, def) = schema.deref(t)
        if (v == NullValue && rt.nullable) return v
        val rk = rt.kind
        val out = when {
            rk is TypeKind.UnionType -> {
                val cycle = (t.kind as? TypeKind.NamedType)?.let { schema.aliasCycle(it.name, rt) }
                if (cycle != null) {
                    issue("type alias cycle through $cycle")
                    v
                } else {
                    union(v, rk.members, t)
                }
            }
            def is Def.Record -> record(v, def)
            def is Def.Enum -> variant(v, def.variants)
            rk is TypeKind.NamedType -> {
                issue(if (schema.def(rk.name) != null) "type alias cycle through ${rk.name}" else "unknown type ${rk.name}")
                v
            }
            else -> structural(v, rk)
        }
        val chain = schema.aliasChain(t)
        chain.forEachIndexed { i, link ->
            val alias = if (i > 0) (chain[i - 1].kind as? TypeKind.NamedType)?.name else null
            constraints(out, link.constraints, alias)
        }
        return out
    }

    private fun union(v: Value, members: List<TypeRef>, shown: TypeRef): Value {
        val mark = issues.size
        val kmark = keyed
        val cmark = classes.size
        val failures = ArrayList<List<Issue>>()
        for (m in members) {
            val r = check(v, m)
            if (issues.size - mark == keyed - kmark || fuel <= 0) return r
            failures.add(issues.subList(mark, issues.size).toList())
            while (issues.size > mark) issues.removeAt(issues.size - 1)
            while (classes.size > cmark) classes.removeAt(classes.size - 1)
            keyed = kmark
        }
        if (v.asSealed() != null) {
            issue(SEALED_UNCLASSIFIED)
            return v
        }
        if (v.asReference() != null) {
            issue(FILE_UNCLASSIFIED)
            return v
        }
        val sb = StringBuilder()
        // A near miss of a classified member must not show the value either.
        val classified = inside != null || members.any { schema.typeClass(it) != null }
        if (!classified && v !is ListValue && v !is SetValue && v !is TupleValue && v !is MapValue && v !is RecordValue) sb.append(NovaText.flow(v)).append(' ')
        sb.append("matches no member of ").append(shown)
        closest(v, members)?.let { i ->
            val base = path.size
            val detail = failures[i].map { f ->
                val sb2 = StringBuilder()
                (members[i].kind as? TypeKind.NamedType)?.let { sb2.append(it.name).append(": ") }
                if (f.path.segments.size > base) sb2.append(NovaPath(f.path.segments.drop(base))).append(": ")
                sb2.append(f.message).toString()
            }
            sb.append(": ").append(detail.joinToString("; "))
        }
        issue(sb.toString())
        return v
    }

    /** The member whose issues explain a failed union best (§6.4). */
    private fun closest(v: Value, members: List<TypeRef>): Int? {
        if (v is RecordValue) {
            fun score(m: TypeRef) = (schema.deref(m).second as? Def.Record)?.let { d -> v.fields.keys.count { d.field(it) != null } } ?: 0
            val best = members.indices.maxWithOrNull(compareBy<Int> { score(members[it]) }.thenByDescending { it })
            if (best != null && score(members[best]) > 0) return best
        }
        return members.indices.firstOrNull { accepts(v, members[it], HashSet()) }.takeIf { it != -1 }
    }

    private fun accepts(v: Value, t: TypeRef, seen: MutableSet<String>): Boolean {
        if (v == NullValue && t.nullable) return true
        (t.kind as? TypeKind.NamedType)?.let { if (!seen.add(it.name)) return false }
        val (rt, d) = schema.deref(t)
        return when {
            d is Def.Record -> v is RecordValue
            d is Def.Enum -> v is StringValue || v is VariantValue || v is RecordValue
            else -> when (val k = rt.kind) {
                is TypeKind.UnionType -> k.members.any { accepts(v, it, seen) }
                is TypeKind.LiteralType -> v is StringValue && v.value == k.text
                TypeKind.AnyType -> true
                TypeKind.NullType -> v == NullValue
                TypeKind.BoolType -> v is BoolValue
                is TypeKind.IntType -> v is IntValue
                TypeKind.FloatType -> v is IntValue || v is FloatValue
                TypeKind.DecimalType, TypeKind.RationalType -> Numbers.isNumber(v) || v is StringValue
                TypeKind.StringType -> v is StringValue
                TypeKind.BytesType -> v is BytesValue || v is StringValue
                TypeKind.TimestampType -> v is TimestampValue || v is StringValue
                TypeKind.DurationType -> v is DurationValue || v is StringValue
                is TypeKind.ListType -> v is ListValue
                is TypeKind.SetType -> v is SetValue || v is ListValue
                is TypeKind.TupleType -> v is TupleValue || v is ListValue
                is TypeKind.MapType -> v is MapValue || v is RecordValue
                else -> false
            }
        }
    }

    private fun mismatch(expected: String, v: Value) {
        val hint = if (v is StringValue && v.value.length > 1 && v.value.endsWith(",")) "; block entries end at the line break, drop the trailing `,`" else ""
        issue("expected $expected, found ${NovaPath.kindName(v)}$hint")
    }

    private fun lexical(s: String, what: String, f: (String) -> Value): Value = try {
        f(s)
    } catch (e: IllegalArgumentException) {
        issue("string is not a valid $what: ${shown { e.message ?: "" }}")
        StringValue(s)
    }

    private fun structural(v: Value, kind: TypeKind): Value = when {
        kind == TypeKind.AnyType -> v
        kind == TypeKind.NullType && v == NullValue -> v
        kind == TypeKind.BoolType && v is BoolValue -> v
        kind is TypeKind.IntType && v is IntValue -> {
            if (v.value < kind.kind.lo || v.value > kind.kind.hi) issue("${shown { v.value.toString() }} is out of range for ${kind.kind.typeName}")
            v
        }
        kind == TypeKind.FloatType && v is FloatValue -> v
        kind == TypeKind.FloatType && v is IntValue && v.value.abs() <= TWO_53 -> FloatValue(v.value.toDouble())
        kind == TypeKind.DecimalType && v is DecimalValue -> v
        kind == TypeKind.DecimalType && v is IntValue -> DecimalValue(v.value, 0)
        kind == TypeKind.DecimalType && v is FloatValue && v.value.isFinite() -> Scalars.parseDecimal(Scalars.floatText(v.value))
        kind == TypeKind.DecimalType && v is StringValue -> lexical(v.value, "decimal") { Scalars.parseDecimal(it) }
        kind == TypeKind.DecimalType && v is RationalValue && rationalToDecimal(v.value) != null -> rationalToDecimal(v.value)!!
        kind == TypeKind.RationalType && v is RationalValue -> v
        kind == TypeKind.RationalType && v is IntValue -> RationalValue(Rational(v.value, BigInteger.ONE))
        kind == TypeKind.RationalType && v is DecimalValue -> decimalToRational(v)?.let(::RationalValue) ?: run {
            issue("decimal is too large to represent as a rational")
            v
        }
        kind == TypeKind.RationalType && v is StringValue -> lexical(v.value, "rational") { RationalValue(Rational.parse(it)) }
        kind == TypeKind.StringType && v is StringValue -> v
        kind is TypeKind.LiteralType && v is StringValue && v.value == kind.text -> v
        kind == TypeKind.BytesType && v is BytesValue -> v
        kind == TypeKind.BytesType && v is StringValue -> lexical(v.value, "bytes") { BytesValue(Scalars.parseBase64(it)) }
        kind == TypeKind.TimestampType && v is TimestampValue -> v
        kind == TypeKind.TimestampType && v is StringValue -> lexical(v.value, "timestamp") { TimestampValue(Scalars.parseTimestamp(it)) }
        kind == TypeKind.DurationType && v is DurationValue -> v
        kind == TypeKind.DurationType && v is StringValue -> lexical(v.value, "duration") { DurationValue(Scalars.parseDuration(it)) }
        kind is TypeKind.ListType && v is ListValue -> ListValue(elements(v.items, kind.element))
        kind is TypeKind.SetType && (v is SetValue || v is ListValue) -> {
            val source = if (v is SetValue) v.items else (v as ListValue).items
            if (source.any { it.containsReferences() }) issue(REFERENCE_KEY)
            val items = elements(source, kind.element)
            try {
                SetValue(items)
            } catch (e: IllegalArgumentException) {
                issue(shown { e.message ?: "duplicate set element" })
                ListValue(items)
            }
        }
        kind is TypeKind.TupleType && (v is TupleValue || v is ListValue) -> {
            val items = if (v is TupleValue) v.items else (v as ListValue).items
            if (items.size != kind.items.size) {
                issue("expected a ${kind.items.size}-tuple, found ${items.size} elements")
                TupleValue(items)
            } else {
                TupleValue(items.mapIndexed { i, x -> at(Segment.Index(i.toLong())) { check(x, kind.items[i]) } })
            }
        }
        kind is TypeKind.MapType && v is MapValue ->
            uniqueKeys(v.entries.map { (k, x) -> key(k, kind.key) to at(Segment.Key(k)) { check(x, kind.value) } })
        kind is TypeKind.MapType && v is RecordValue ->
            uniqueKeys(v.fields.map { (k, x) -> key(StringValue(k), kind.key) to at(Segment.Field(k)) { check(x, kind.value) } })
        else -> {
            mismatch(TypeRef(kind).toString(), v)
            v
        }
    }

    private fun uniqueKeys(entries: List<Pair<Value, Value>>): Value = try {
        MapValue(entries)
    } catch (e: IllegalArgumentException) {
        issue(shown { e.message ?: "duplicate map key" })
        // An unresolved stand-in: the entries as a list of pairs, which the caller reports anyway.
        ListValue(entries.map { (k, x) -> TupleValue(listOf(k, x)) })
    }

    /** A map key, with its issues reported at the map's path. */
    private fun key(k: Value, kt: TypeRef): Value {
        if (k.containsReferences()) issue(REFERENCE_KEY)
        val mark = issues.size
        val out = check(k, kt)
        for (i in mark until issues.size) {
            val is0 = issues[i]
            issues[i] = Issue(NovaPath(is0.path.segments.take(path.size)), "key " + is0.message)
        }
        return out
    }

    private fun elements(items: List<Value>, et: TypeRef): List<Value> {
        val keys = schema.keyFieldsOf(et)
        val out = items.mapIndexed { i, x -> at(if (pass.stable) stableSegment(x, keys) else Segment.Index(i.toLong())) { check(x, et) } }
        // References in @key fields would change the element's identity at load time.
        out.forEachIndexed { i, x ->
            if (x is RecordValue && keys.any { x[it]?.containsReferences() == true }) at(Segment.Index(i.toLong())) { issue(REFERENCE_KEY) }
        }
        if (keys.isNotEmpty()) {
            val seen = HashSet<List<Value?>>()
            out.forEachIndexed { i, x ->
                if (x is RecordValue && !seen.add(keys.map { x[it] })) {
                    keyed++
                    at(Segment.Index(i.toLong())) { issue("duplicate @key (${keys.joinToString(", ")})") }
                }
            }
        }
        return out
    }

    private fun record(v: Value, def: Def.Record): Value {
        if (v !is RecordValue) {
            mismatch("record", v)
            return v
        }
        val out = LinkedHashMap<String, Value>()
        val rest = LinkedHashMap(v.fields)
        for (f in def.fields) {
            at(Segment.Field(f.name)) {
                val x = rest.remove(f.name)
                when {
                    x != null -> out[f.name] = check(x, f.type)
                    f.default != null && pass.applyDefaults -> out[f.name] = check(f.default, f.type)
                    f.default != null || f.optional || pass.partial -> {}
                    else -> issue("missing required field")
                }
            }
        }
        if (!pass.partial) rules(out, def)
        for ((k, x) in rest) {
            if (!def.open) at(Segment.Field(k)) { issue("unknown field") }
            out[k] = x
        }
        return RecordValue(out)
    }

    private fun rules(r: Map<String, Value>, def: Def.Record) {
        for (rule in def.rules) {
            val present = rule.fields.filter { r[it].let { x -> x != null && x != NullValue } }
            if (!rule.kind.allows(present.size, rule.fields.size)) {
                val which = if (present.isEmpty()) "" else " (${present.joinToString(", ")})"
                issue("$rule: ${present.size} present$which; expected ${rule.kind.expected}")
            }
        }
    }

    private fun variant(input: Value, vs: List<VariantDef>): Value {
        var v = input
        if (v is RecordValue && v.fields.size == 1) {
            val (tag, payload) = v.fields.entries.first()
            if (vs.any { it.payload != null && it.name == tag }) v = VariantValue(tag, payload)
        }
        val names = vs.joinToString(" | ") { Scalars.keyText(it.name) }
        return when (v) {
            is StringValue -> {
                val d = vs.firstOrNull { it.name == v.value }
                when {
                    d == null -> issue("unknown variant ${shown { Scalars.quote(v.value) }}; expected one of $names")
                    d.payload != null -> issue("variant ${shown { v.value }} requires a payload")
                    else -> return VariantValue(v.value)
                }
                v
            }
            is VariantValue -> {
                val d = vs.firstOrNull { it.name == v.tag }
                val p = v.payload
                when {
                    d == null -> {
                        issue("unknown variant ${shown { Scalars.quote(v.tag) }}; expected one of $names")
                        v
                    }
                    d.payload == null && p == null -> v
                    d.payload != null && p != null -> VariantValue(v.tag, at(Segment.Field(v.tag)) { check(p, d.payload) })
                    d.payload == null -> {
                        issue("variant ${shown { v.tag }} takes no payload")
                        v
                    }
                    else -> {
                        issue("variant ${shown { v.tag }} requires a payload")
                        v
                    }
                }
            }
            else -> {
                mismatch("variant ($names)", v)
                v
            }
        }
    }

    private fun constraints(v: Value, c: Constraints, alias: String?) {
        c.range?.let { (lo, hi) ->
            if (Numbers.isNumber(v)) {
                val loOk = lo == null || (Numbers.compare(lo, v) ?: 1) <= 0
                val hiOk = hi == null || (Numbers.compare(v, hi) ?: 1) <= 0
                if (!loOk || !hiOk) issue("${shown { numText(v) }} is outside @range(${lo?.let(::numText) ?: ""}..${hi?.let(::numText) ?: ""})")
            }
        }
        val p = c.pattern
        if (p != null && v is StringValue && !p.matches(v.value)) {
            val q = shown { Scalars.quote(v.value) }
            issue(if (alias != null) "$q is not a $alias" else "$q does not match @pattern(${Scalars.quote(p.source)})")
        }
        c.len?.let { (lo, hi) ->
            val len: Long? = when (v) {
                is StringValue -> c.lenUnit.measure(v.value).toLong()
                is BytesValue -> v.value.size.toLong()
                is ListValue -> v.items.size.toLong()
                is SetValue -> v.items.size.toLong()
                is MapValue -> v.entries.size.toLong()
                is RecordValue -> v.fields.size.toLong()
                else -> null
            }
            if (len != null && ((lo != null && len < lo) || (hi != null && len > hi))) {
                val unit = if (v is StringValue && c.lenUnit != LenUnit.SCALARS) ", ${c.lenUnit.unitName}" else ""
                issue("length $len is outside @len(${lo ?: ""}..${hi ?: ""}$unit)")
            }
        }
    }

    private companion object {
        const val MAX_DEPTH = 384
        const val SEALED_UNCLASSIFIED = "sealed value in a position whose type is not classified"
        const val FILE_UNCLASSIFIED = "@file reference in a position whose type is not classified; use @env, or mark the field @secret"
        const val REFERENCE_KEY = "@file and @env references cannot be map keys, set elements or @key fields"

        /** An element's stable path segment: `[k=value]` by its single `@key` field, else `[*]`. */
        fun stableSegment(v: Value, keys: List<String>): Segment {
            val kv = (v as? RecordValue)?.get(keys.singleOrNull() ?: return Segment.All) ?: return Segment.All
            return Segment.Match(keys.single(), kv)
        }
        val TWO_53: BigInteger = BigInteger.ONE.shiftLeft(53)
        val TWO: BigInteger = BigInteger.valueOf(2)
        val FIVE: BigInteger = BigInteger.valueOf(5)

        fun nodes(v: Value): Long = 1 + when (v) {
            is ListValue -> v.items.sumOf(::nodes)
            is SetValue -> v.items.sumOf(::nodes)
            is TupleValue -> v.items.sumOf(::nodes)
            is MapValue -> v.entries.sumOf { (k, x) -> nodes(k) + nodes(x) }
            is RecordValue -> v.fields.values.sumOf(::nodes)
            is VariantValue -> v.payload?.let(::nodes) ?: 0
            else -> 0
        }

        /** A rational whose denominator has no prime factors but 2 and 5, as an exact decimal. */
        fun rationalToDecimal(r: Rational): DecimalValue? {
            var d = r.denominator
            var twos = 0
            var fives = 0
            while (d.mod(TWO).signum() == 0) {
                d /= TWO
                twos++
            }
            while (d.mod(FIVE).signum() == 0) {
                d /= FIVE
                fives++
            }
            if (d != BigInteger.ONE) return null
            val k = maxOf(twos, fives)
            val coefficient = r.numerator * BigInteger.TEN.pow(k) / r.denominator
            return runCatching { DecimalValue(coefficient, -k) }.getOrNull()
        }

        fun decimalToRational(d: DecimalValue): Rational? = runCatching {
            if (d.exponent >= 0) {
                require(d.exponent <= 39)
                Rational(d.coefficient * BigInteger.TEN.pow(d.exponent), BigInteger.ONE)
            } else {
                require(d.exponent >= -39)
                Rational(d.coefficient, BigInteger.TEN.pow(-d.exponent))
            }
        }.getOrNull()
    }
}
