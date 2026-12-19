package dev.novafile.nova.schema

import dev.novafile.nova.NovaText
import dev.novafile.nova.Scalars

/** Long-form type text and the canonical schema text (§6.6), as the reference implementation writes them. */
internal object SchemaText {
    fun type(t: TypeRef): String {
        val sb = StringBuilder()
        when (val k = t.kind) {
            TypeKind.AnyType -> sb.append("any")
            TypeKind.NullType -> sb.append("null")
            TypeKind.BoolType -> sb.append("bool")
            is TypeKind.IntType -> sb.append(k.kind.typeName)
            TypeKind.FloatType -> sb.append("float")
            TypeKind.DecimalType -> sb.append("decimal")
            TypeKind.RationalType -> sb.append("rational")
            TypeKind.StringType -> sb.append("string")
            TypeKind.BytesType -> sb.append("bytes")
            TypeKind.TimestampType -> sb.append("timestamp")
            TypeKind.DurationType -> sb.append("duration")
            is TypeKind.ListType -> sb.append("list<").append(type(k.element)).append('>')
            is TypeKind.SetType -> sb.append("set<").append(type(k.element)).append('>')
            is TypeKind.MapType -> sb.append("map<").append(type(k.key)).append(", ").append(type(k.value)).append('>')
            is TypeKind.TupleType -> {
                sb.append('(').append(k.items.joinToString(", ") { type(it) })
                if (k.items.size == 1) sb.append(',')
                sb.append(')')
            }
            is TypeKind.NamedType -> sb.append(k.name)
            is TypeKind.LiteralType -> sb.append(Scalars.quote(k.text))
            is TypeKind.UnionType -> sb.append(k.members.joinToString(" | ") { type(it) })
        }
        if (t.nullable) sb.append('?')
        val c = t.constraints
        c.range?.let { (lo, hi) -> sb.append(" @range(").append(lo?.let(::numText) ?: "").append("..").append(hi?.let(::numText) ?: "").append(')') }
        c.len?.let { (lo, hi) ->
            sb.append(" @len(").append(lo ?: "").append("..").append(hi ?: "")
            if (c.lenUnit != LenUnit.SCALARS) sb.append(", ").append(c.lenUnit.unitName)
            sb.append(')')
        }
        c.pattern?.let { sb.append(" @pattern(").append(Scalars.quote(it.source)).append(')') }
        c.classification?.let { sb.append(" @").append(it.className) }
        return sb.toString()
    }

    fun canonical(s: Schema): String {
        val sb = StringBuilder()
        if (s.name != null && s.version != null) sb.append("@schema ").append(s.name).append('@').append(s.version).append('\n')
        for ((alias, ref) in s.importRefs) sb.append("@import ").append(ref).append(" as ").append(alias).append('\n')
        s.root?.let { sb.append("@root ").append(type(it)).append('\n') }
        for ((name, def) in s.defs.entries.sortedBy { it.key }) {
            sb.append('\n')
            when (def) {
                is Def.Alias -> sb.append("type ").append(name).append(" = ").append(type(def.type)).append('\n')
                is Def.Enum -> {
                    sb.append("enum ").append(name)
                    def.classification?.let { sb.append(" @").append(it.className) }
                    sb.append(":\n")
                    for (v in def.variants) {
                        sb.append("  ").append(Scalars.keyText(v.name))
                        v.payload?.let { sb.append('(').append(type(it)).append(')') }
                        v.id?.let { sb.append(" @id(").append(it).append(')') }
                        sb.append('\n')
                    }
                }
                is Def.Record -> {
                    sb.append("record ").append(name)
                    if (def.open) sb.append(" @open")
                    def.rules.forEach { sb.append(' ').append(it) }
                    def.classification?.let { sb.append(" @").append(it.className) }
                    sb.append(":\n")
                    for (f in def.fields) {
                        sb.append("  ").append(Scalars.keyText(f.name)).append(if (f.optional) "?" else "").append(": ").append(type(f.type))
                        if (f.key) sb.append(" @key")
                        f.id?.let { sb.append(" @id(").append(it).append(')') }
                        if (f.deprecated) sb.append(" @deprecated")
                        f.default?.let { sb.append(" = ").append(NovaText.flow(it)) }
                        sb.append('\n')
                    }
                }
            }
        }
        return sb.toString()
    }
}
