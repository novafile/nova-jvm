package dev.novafile.nova.schema

import dev.novafile.nova.ListValue
import dev.novafile.nova.MapValue
import dev.novafile.nova.PositionalCodec
import dev.novafile.nova.RecordValue
import dev.novafile.nova.SetValue
import dev.novafile.nova.TupleValue
import dev.novafile.nova.Value
import dev.novafile.nova.VariantValue

/**
 * The positional profile (SPEC §4.12) for the records of a stream: each item of the schema's list `@root` is
 * written as a tuple of its fields in declared order, with `!_` for absent fields, and validated on reading.
 */
internal class Positional(private val schema: Schema) : PositionalCodec {
    private val item: TypeRef by lazy {
        val root = schema.root ?: throw IllegalArgumentException("the positional profile needs a schema with @root")
        (schema.deref(root).first.kind as? TypeKind.ListType)?.element
            ?: throw IllegalArgumentException("a stream of positional records needs a list @root, not $root")
    }

    override val reference: String = "${schema.reference ?: "anonymous"}#${schema.fingerprint()}"

    override fun encodeItem(value: Value): Value = out(resolve(value), item, "")

    override fun decodeItem(value: Value): Value = resolve(inp(value, item, ""))

    private fun resolve(v: Value): Value {
        val (out, issues) = Resolver(schema, Resolver.Pass.RESOLVE).run(v, item)
        require(issues.isEmpty()) { issues.joinToString("; ") }
        return out
    }

    private fun out(v: Value, t: TypeRef, at: String): Value {
        require(!(v is VariantValue && v.tag == ABSENT)) { "$at: the variant tag `_` is reserved in the positional profile" }
        val (rt, def) = schema.deref(t)
        val k = rt.kind
        return when {
            v is RecordValue && def is Def.Record -> {
                v.fields.keys.firstOrNull { def.field(it) == null }?.let { throw IllegalArgumentException("$at.$it: unknown fields cannot be written positionally") }
                TupleValue(def.fields.map { f -> v[f.name]?.let { out(it, f.type, "$at.${f.name}") } ?: VariantValue(ABSENT) })
            }
            v is VariantValue && v.payload != null && def is Def.Enum -> {
                val p = v.payload!!
                VariantValue(v.tag, def.variants.firstOrNull { it.name == v.tag }?.payload?.let { out(p, it, "$at!${v.tag}") } ?: p)
            }
            v is ListValue && k is TypeKind.ListType -> ListValue(v.items.mapIndexed { i, x -> out(x, k.element, "$at[$i]") })
            v is SetValue && k is TypeKind.SetType -> SetValue(v.items.mapIndexed { i, x -> out(x, k.element, "$at[$i]") })
            v is TupleValue && k is TypeKind.TupleType -> TupleValue(v.items.zip(k.items).mapIndexed { i, (x, xt) -> out(x, xt, "$at[$i]") })
            v is MapValue && k is TypeKind.MapType -> MapValue(v.entries.map { (key, x) -> key to out(x, k.value, "$at[…]") })
            else -> v
        }
    }

    private fun inp(v: Value, t: TypeRef, at: String): Value {
        val (rt, def) = schema.deref(t)
        val k = rt.kind
        val seq = (v as? TupleValue)?.items ?: (v as? ListValue)?.items
        return when {
            seq != null && def is Def.Record -> {
                require(seq.size == def.fields.size) { "$at: expected ${def.fields.size} positional fields, found ${seq.size}" }
                val r = LinkedHashMap<String, Value>()
                def.fields.zip(seq).forEach { (f, x) -> if (!(x is VariantValue && x.tag == ABSENT && x.payload == null)) r[f.name] = inp(x, f.type, "$at.${f.name}") }
                RecordValue(r)
            }
            v is VariantValue && v.payload != null && def is Def.Enum -> {
                val p = v.payload!!
                VariantValue(v.tag, def.variants.firstOrNull { it.name == v.tag }?.payload?.let { inp(p, it, "$at!${v.tag}") } ?: p)
            }
            v is ListValue && k is TypeKind.ListType -> ListValue(v.items.mapIndexed { i, x -> inp(x, k.element, "$at[$i]") })
            (v is SetValue || v is ListValue) && k is TypeKind.SetType ->
                SetValue(((v as? SetValue)?.items ?: (v as ListValue).items).mapIndexed { i, x -> inp(x, k.element, "$at[$i]") })
            seq != null && k is TypeKind.TupleType -> {
                require(seq.size == k.items.size) { "$at: expected a ${k.items.size}-tuple, found ${seq.size} elements" }
                TupleValue(seq.zip(k.items).mapIndexed { i, (x, xt) -> inp(x, xt, "$at[$i]") })
            }
            v is MapValue && k is TypeKind.MapType -> MapValue(v.entries.map { (key, x) -> key to inp(x, k.value, "$at[…]") })
            else -> v
        }
    }

    private companion object {
        const val ABSENT = "_"
    }
}
