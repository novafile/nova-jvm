package dev.novafile.nova.schema

import dev.novafile.nova.IntValue
import dev.novafile.nova.Numbers
import dev.novafile.nova.Value
import java.math.BigInteger

/** One difference between two schema versions (§6.5). */
data class Change(val breaking: Boolean, val at: String, val message: String) {
    override fun toString() = "${if (breaking) "BREAKING" else "ok      "} $at: $message"
}

/** How two schema versions differ overall. */
enum class ChangeKind { NONE, COMPATIBLE, BREAKING }

/** The result of checking a release from one schema version to the next (§6.7). */
data class VersionCheck(
    val changes: List<Change>,
    val kind: ChangeKind,
    val old: SemVer,
    val new: SemVer,
    /** The smallest version the release rules allow for [kind]. */
    val minimum: SemVer,
    /** Violations of the release rules; empty if the new version is acceptable. */
    val problems: List<String>,
) {
    val accepted get() = problems.isEmpty()
}

/** Schema evolution (§6.5) and the SemVer release rules and compatibility contract (§6.7). */
object Compatibility {
    /** Every change from [old] to [new], each classified as compatible or breaking (§6.5). */
    @JvmStatic
    fun changes(old: Schema, new: Schema): List<Change> {
        val out = ArrayList<Change>()
        val push = { breaking: Boolean, at: String, m: String -> out.add(Change(breaking, at, m)); Unit }
        val s = old to new
        if (old.root != new.root) push(true, "@root", "root changed from ${old.root ?: "none"} to ${new.root ?: "none"}")
        for ((name, od) in old.defs) {
            val nd = new.def(name)
            if (nd == null) {
                push(true, name, "definition removed")
                continue
            }
            defChanges(s, name, od, nd, push)
        }
        for (name in usedImports(old)) {
            val od = old.def(name)
            val nd = new.def(name)
            if (od != null && nd != null) defChanges(s, name, od, nd, push)
        }
        for (name in new.defs.keys) if (old.def(name) == null) push(false, name, "definition added")
        return out
    }

    /** Check the release from [old] to [new] against the rules of §6.7. Throws [IllegalArgumentException] for unnamed or differently named schemas. */
    @JvmStatic
    fun checkVersions(old: Schema, new: Schema): VersionCheck {
        val on = requireNotNull(old.name) { "old schema has no `@schema name@version`" }
        val nn = requireNotNull(new.name) { "new schema has no `@schema name@version`" }
        require(on == nn) { "schema names differ: $on vs $nn" }
        val ov = SemVer.parse(old.version!!)
        val nv = SemVer.parse(new.version!!)
        val changes = changes(old, new)
        val kind = when {
            changes.any { it.breaking } -> ChangeKind.BREAKING
            bodyText(old) != bodyText(new) -> ChangeKind.COMPATIBLE
            else -> ChangeKind.NONE
        }
        val minimum = requiredBump(ov, kind)
        val problems = ArrayList<String>()
        if (nv <= ov) {
            problems.add("new version $nv must be greater than $ov")
        } else if (!nv.isPrerelease) {
            val ok = when (kind) {
                ChangeKind.BREAKING -> !canRead(nv, ov)
                ChangeKind.COMPATIBLE -> nv >= minimum &&
                    (nv.major != ov.major || (nv.major.signum() == 0 && nv.minor != ov.minor) || canRead(nv, ov) || (ov.major.signum() == 0 && ov.minor.signum() == 0))
                ChangeKind.NONE -> true
            }
            if (!ok) problems.add(if (kind == ChangeKind.BREAKING) "breaking changes require at least $minimum, got $nv" else "these changes require at least $minimum, got $nv")
        }
        return VersionCheck(changes, kind, ov, nv, minimum, problems)
    }

    /** The compatibility contract (§6.7): whether a reader holding [reader] can read data written against [data]. */
    @JvmStatic
    fun canRead(reader: SemVer, data: SemVer): Boolean {
        fun zeroZero(v: SemVer) = v.major.signum() == 0 && v.minor.signum() == 0
        if (reader.isPrerelease || data.isPrerelease || zeroZero(reader) || zeroZero(data)) return reader == data
        if (reader.major != data.major) return false
        if (reader.major.signum() == 0 && reader.minor != data.minor) return false
        return reader >= data
    }

    /** The smallest version after [old] that a release with changes of [kind] may take (§6.7). */
    @JvmStatic
    fun requiredBump(old: SemVer, kind: ChangeKind): SemVer {
        val (ma, mi, pa) = Triple(old.major, old.minor, old.patch)
        fun v(a: BigInteger, b: BigInteger, c: BigInteger) = SemVer.parse("$a.$b.$c")
        val one = BigInteger.ONE
        val zero = BigInteger.ZERO
        return when {
            kind == ChangeKind.NONE -> v(ma, mi, pa + one)
            ma.signum() == 0 && mi.signum() == 0 -> v(zero, zero, pa + one)
            kind == ChangeKind.BREAKING && ma.signum() == 0 -> v(zero, mi + one, zero)
            kind == ChangeKind.COMPATIBLE && ma.signum() == 0 -> v(zero, mi, pa + one)
            kind == ChangeKind.BREAKING -> v(ma + one, zero, zero)
            else -> v(ma, mi + one, zero)
        }
    }

    /** The canonical text without the `@schema` line: equal bodies mean no change at all. */
    private fun bodyText(s: Schema) = s.canonicalText().lines().filterNot { it.startsWith("@schema ") }.joinToString("\n")

    private fun defChanges(s: Pair<Schema, Schema>, name: String, od: Def, nd: Def, push: (Boolean, String, String) -> Unit) {
        classChange(push, name, s.first.defClass(name), s.second.defClass(name))
        when {
            od is Def.Alias && nd is Def.Alias -> {
                if (!widens(s, od.type, nd.type, 0)) push(true, name, "type ${od.type} narrowed or changed to ${nd.type}")
                typeClassChanges(s, name, od.type, nd.type, push)
            }
            od is Def.Enum && nd is Def.Enum -> enumChanges(s, name, od.variants, nd.variants, push)
            od is Def.Record && nd is Def.Record -> recordChanges(s, name, od, nd, push)
            else -> push(true, name, "definition kind changed")
        }
    }

    private fun recordChanges(s: Pair<Schema, Schema>, name: String, a: Def.Record, b: Def.Record, push: (Boolean, String, String) -> Unit) {
        if (a.open && !b.open) push(true, name, "record closed (@open removed)")
        for (f in a.fields) {
            val at = "$name.${f.name}"
            val g = b.fields.firstOrNull { f.id != null && it.id == f.id } ?: b.field(f.name)
            if (g == null) {
                if (b.open) push(false, at, "field removed (record is @open, old data still accepted)") else push(true, at, "field removed; old data containing it is rejected")
                continue
            }
            if (g.name != f.name) push(true, at, "renamed to ${g.name} (same @id; compatible for positional/binary encodings only)")
            if (!widens(s, f.type, g.type, 0)) push(true, at, "type ${f.type} changed incompatibly to ${g.type}")
            typeClassChanges(s, at, f.type, g.type, push)
            if (f.id != null && g.id != f.id) push(true, at, "@id ${g.id?.let { "changed to $it" } ?: "removed"} (Protobuf uses it as the field number)")
            if ((f.optional || f.default != null) && !g.optional && g.default == null) push(true, at, "field may no longer be absent (optional or default removed)")
            if (f.key != g.key) push(g.key, at, if (g.key) "@key added" else "@key removed")
        }
        for (g in b.fields) {
            if (a.fields.any { it.name == g.name || (g.id != null && it.id == g.id) }) continue
            val at = "$name.${g.name}"
            when {
                g.key -> push(true, at, "@key field added; existing list elements may now collide")
                g.optional || g.default != null -> push(false, at, "field added")
                else -> push(true, at, "required field added without a default")
            }
        }
        fun same(x: RecordRule, y: RecordRule) = x.kind == y.kind && x.fields.size == y.fields.size && x.fields.all { it in y.fields }
        for (r in b.rules) if (a.rules.none { same(it, r) }) push(true, name, "record rule $r added; old data may break it")
        for (r in a.rules) if (b.rules.none { same(it, r) }) push(false, name, "record rule $r removed")
    }

    private fun enumChanges(s: Pair<Schema, Schema>, name: String, a: List<VariantDef>, b: List<VariantDef>, push: (Boolean, String, String) -> Unit) {
        val hint = "Protobuf numbers variants without @id by position; give the variants @id(n) to make reordering safe"
        val ids = (a + b).any { it.id != null }
        fun number(v: VariantDef, position: Int) = v.id ?: (position + 1)
        val keptA = a.filter { x -> b.any { it.name == x.name } }.map { it.name }
        val keptB = b.filter { x -> a.any { it.name == x.name } }.map { it.name }
        a.forEachIndexed { i, v ->
            val at = "$name.${v.name}"
            val j = b.indexOfFirst { it.name == v.name }
            if (j < 0) {
                val shifts = !ids && a.drop(i + 1).any { it.name in keptA }
                push(true, at, if (shifts) "variant removed; later variants shift position ($hint)" else "variant removed")
                return@forEachIndexed
            }
            val oldN = number(v, i)
            val newN = number(b[j], j)
            if (oldN != newN) {
                if (ids) {
                    push(true, at, "variant number changed from $oldN to $newN (its @id, or its position without one; Protobuf puts it on the wire)")
                } else if (keptA.indexOf(v.name) != keptB.indexOf(v.name)) {
                    push(true, at, "variant moved from position $oldN to $newN ($hint)")
                }
            }
            val op = v.payload
            val np = b[j].payload
            when {
                op == null && np == null -> {}
                op != null && np != null && widens(s, op, np, 0) -> typeClassChanges(s, at, op, np, push)
                else -> push(true, at, "variant payload changed incompatibly")
            }
        }
        b.forEachIndexed { j, w ->
            if (a.any { it.name == w.name }) return@forEachIndexed
            val at = "$name.${w.name}"
            val n = number(w, j)
            val clash = a.withIndex().firstOrNull { (i, v) -> number(v, i) == n }?.value
            when {
                clash != null && ids -> push(true, at, "variant added with number $n, which old variant ${clash.name} had")
                clash != null -> push(true, at, "variant inserted at position $n, which old variant ${clash.name} had ($hint)")
                else -> push(false, at, "variant added (old readers will reject it)")
            }
        }
    }

    /** A change of class at [at] (proposal 0009): raising it is compatible, declassifying is breaking. */
    private fun classChange(push: (Boolean, String, String) -> Unit, at: String, old: Classification?, new: Classification?) {
        fun name(c: Classification?) = c?.let { "@${it.className}" } ?: "no class"
        val o = old?.ordinal ?: -1
        val n = new?.ordinal ?: -1
        when {
            o < n -> push(false, at, "class raised from ${name(old)} to ${name(new)}")
            o > n -> push(true, at, "declassified from ${name(old)} to ${name(new)}")
        }
    }

    /** Class changes between types [a] (old) and [b] (new), at the top level and in matching type arguments. */
    private fun typeClassChanges(s: Pair<Schema, Schema>, at: String, a: TypeRef, b: TypeRef, push: (Boolean, String, String) -> Unit) {
        classChange(push, at, s.first.typeClass(a), s.second.typeClass(b))
        val ak = a.kind
        val bk = b.kind
        val pairs: List<Pair<TypeRef, TypeRef>> = when {
            (ak is TypeKind.ListType || ak is TypeKind.SetType) && (bk is TypeKind.ListType || bk is TypeKind.SetType) -> listOf(element(ak) to element(bk))
            ak is TypeKind.MapType && bk is TypeKind.MapType -> listOf(ak.key to bk.key, ak.value to bk.value)
            ak is TypeKind.TupleType && bk is TypeKind.TupleType -> ak.items.zip(bk.items)
            ak is TypeKind.UnionType && bk is TypeKind.UnionType -> ak.members.zip(bk.members)
            else -> emptyList()
        }
        for ((x, y) in pairs) typeClassChanges(s, "$at (in $a)", x, y, push)
    }

    private fun element(k: TypeKind) = if (k is TypeKind.ListType) k.element else (k as TypeKind.SetType).element

    /** Whether every value of [old] resolves under [new], through the member at the same union position (§6.5). */
    private fun widens(s: Pair<Schema, Schema>, old: TypeRef, new: TypeRef, depth: Int): Boolean {
        if (depth > 64) return false
        val w = { a: TypeRef, b: TypeRef -> widens(s, a, b, depth + 1) }
        if (old == new) return true
        if (new.kind == TypeKind.AnyType) return true
        val sameName = old.kind is TypeKind.NamedType && new.kind is TypeKind.NamedType && (old.kind as TypeKind.NamedType).name == (new.kind as TypeKind.NamedType).name
        fun isUnion(sc: Schema, t: TypeRef) = sc.deref(t).first.kind is TypeKind.UnionType
        if (!sameName && (isUnion(s.first, old) || isUnion(s.second, new))) {
            val a = ArrayList<TypeRef>()
            val b = ArrayList<TypeRef>()
            val aNull = positionalMembers(s.first, old, a, 0) ?: return false
            val bNull = positionalMembers(s.second, new, b, 0) ?: return false
            if (aNull && !bNull) return false
            if (a.isEmpty()) return true
            val last = a.size - 1
            return b.size >= a.size && a.subList(0, last) == b.subList(0, last) && w(a[last], b[last])
        }
        if (!sameName) {
            fun expand(sc: Schema, t: TypeRef): TypeRef? {
                val k = t.kind as? TypeKind.NamedType ?: return null
                if (!t.constraints.isEmpty) return null
                val d = sc.def(k.name) as? Def.Alias ?: return null
                return d.type.copy(nullable = t.nullable || d.type.nullable)
            }
            val ea = expand(s.first, old)
            val eb = expand(s.second, new)
            if (ea != null || eb != null) return w(ea ?: old, eb ?: new)
        }
        if (old.nullable && !new.nullable) return false
        (old.kind as? TypeKind.LiteralType)?.let { lit ->
            return when (val nk = new.kind) {
                is TypeKind.LiteralType -> lit.text == nk.text
                TypeKind.StringType -> {
                    val c = new.constraints
                    val len = c.lenUnit.measure(lit.text).toLong()
                    val lo = c.len?.first
                    val hi = c.len?.second
                    (lo == null || lo <= len) && (hi == null || len <= hi) && (c.pattern?.matches(lit.text) ?: true)
                }
                else -> false
            }
        }
        val ok = when (val ok0 = old.kind) {
            is TypeKind.IntType -> when (val nk = new.kind) {
                is TypeKind.IntType, TypeKind.DecimalType, TypeKind.RationalType -> true
                TypeKind.FloatType -> ok0.kind in setOf(IntKind.I8, IntKind.I16, IntKind.I32, IntKind.U8, IntKind.U16, IntKind.U32)
                else -> nk == ok0
            }
            is TypeKind.ListType -> when (val nk = new.kind) {
                is TypeKind.ListType -> w(ok0.element, nk.element)
                else -> false
            }
            is TypeKind.SetType -> (new.kind as? TypeKind.SetType)?.let { w(ok0.element, it.element) } ?: false
            is TypeKind.MapType -> (new.kind as? TypeKind.MapType)?.let { w(ok0.key, it.key) && w(ok0.value, it.value) } ?: false
            is TypeKind.TupleType -> (new.kind as? TypeKind.TupleType)?.let { t -> ok0.items.size == t.items.size && ok0.items.indices.all { w(ok0.items[it], t.items[it]) } } ?: false
            else -> ok0 == new.kind
        }
        if (!ok) return false
        val (olo, ohi) = rangeOf(old)
        val (nlo, nhi) = rangeOf(new)
        fun le(a: Value, b: Value) = (Numbers.compare(a, b) ?: 1) <= 0
        val loOk = nlo == null || (olo != null && le(nlo, olo))
        val hiOk = nhi == null || (ohi != null && le(ohi, nhi))
        val olen = old.constraints.len ?: (null to null)
        val nlen = new.constraints.len ?: (null to null)
        val lenOk = (nlen.first == null || (olen.first != null && nlen.first!! <= olen.first!!)) && (nlen.second == null || (olen.second != null && olen.second!! <= nlen.second!!))
        val unitOk = new.constraints.len == null || old.constraints.len == null || old.constraints.lenUnit == new.constraints.lenUnit
        val patternOk = new.constraints.pattern == null || new.constraints.pattern == old.constraints.pattern
        return loOk && hiOk && lenOk && unitOk && patternOk
    }

    /** `@range` combined with the bounds of a sized integer type. */
    private fun rangeOf(t: TypeRef): Pair<Value?, Value?> {
        var (lo, hi) = t.constraints.range ?: (null to null)
        val k = (t.kind as? TypeKind.IntType)?.kind
        if (k != null && k != IntKind.INT) {
            val a = IntValue(k.lo)
            val b = IntValue(k.hi)
            lo = lo?.takeIf { (Numbers.compare(a, it) ?: 1) <= 0 } ?: a
            hi = hi?.takeIf { (Numbers.compare(it, b) ?: 1) <= 0 } ?: b
        }
        return lo to hi
    }

    /** The positional members of [t] (a union flattened through aliases), and whether `null` is admitted; null if too many. */
    private fun positionalMembers(s: Schema, t: TypeRef, out: MutableList<TypeRef>, depth: Int): Boolean? {
        if (out.size > 1024 || depth > 64) return null
        val rt = s.deref(t).first
        return when (val k = rt.kind) {
            is TypeKind.UnionType -> {
                var n = t.nullable
                for (m in k.members) n = (positionalMembers(s, m, out, depth + 1) ?: return null) || n
                n
            }
            TypeKind.NullType -> true
            else -> {
                out.add(t.copy(nullable = false))
                t.nullable || rt.nullable
            }
        }
    }

    /** Imported definitions the schema uses, transitively. */
    private fun usedImports(s: Schema): Set<String> {
        val seen = sortedSetOf<String>()
        val todo = ArrayList<TypeRef>()
        s.root?.let(todo::add)
        fun defTypes(d: Def) = when (d) {
            is Def.Alias -> listOf(d.type)
            is Def.Enum -> d.variants.mapNotNull { it.payload }
            is Def.Record -> d.fields.map { it.type }
        }
        s.defs.values.forEach { todo.addAll(defTypes(it)) }
        while (todo.isNotEmpty()) {
            when (val k = todo.removeAt(todo.size - 1).kind) {
                is TypeKind.NamedType -> if (seen.add(k.name)) s.def(k.name)?.let { todo.addAll(defTypes(it)) }
                is TypeKind.ListType -> todo.add(k.element)
                is TypeKind.SetType -> todo.add(k.element)
                is TypeKind.MapType -> {
                    todo.add(k.key)
                    todo.add(k.value)
                }
                is TypeKind.TupleType -> todo.addAll(k.items)
                is TypeKind.UnionType -> todo.addAll(k.members)
                else -> {}
            }
        }
        return seen.filter { '.' in it }.toSet()
    }
}
