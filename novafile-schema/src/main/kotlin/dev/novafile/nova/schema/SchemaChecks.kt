package dev.novafile.nova.schema

/** Whole-schema checks after parsing: references, alias cycles, keyed unions and defaults (§6.1, §6.2). */
internal object SchemaChecks {
    fun check(s: Schema) {
        fun walk(t: TypeRef) {
            when (val k = t.kind) {
                is TypeKind.NamedType -> if (s.def(k.name) == null) throw SchemaException(0, "unknown type ${k.name}")
                is TypeKind.ListType -> walk(k.element)
                is TypeKind.SetType -> walk(k.element)
                is TypeKind.MapType -> {
                    walk(k.key)
                    walk(k.value)
                }
                is TypeKind.TupleType -> k.items.forEach(::walk)
                is TypeKind.UnionType -> {
                    k.members.forEach(::walk)
                    keyedMembersAgree(s, t)
                }
                else -> {}
            }
        }
        for ((name, d) in s.defs) {
            when (d) {
                is Def.Alias -> {
                    walk(d.type)
                    s.aliasCycle(name, d.type)?.let { throw SchemaException(0, "type alias cycle through $it") }
                }
                is Def.Enum -> d.variants.mapNotNull { it.payload }.forEach(::walk)
                is Def.Record -> d.fields.forEach { walk(it.type) }
            }
        }
        s.root?.let {
            try {
                walk(it)
            } catch (e: SchemaException) {
                throw SchemaException(0, "@root: ${e.reason}")
            }
        }
        for ((name, d) in s.defs) {
            if (d !is Def.Record) continue
            for (f in d.fields) {
                val dv = f.default ?: continue
                val issues = Resolver(s, Resolver.Pass.RESOLVE).run(dv, f.type).second
                if (issues.isNotEmpty()) {
                    throw SchemaException(0, "$name.${f.name}: default does not match ${f.type}: ${issues.joinToString("; ")}")
                }
            }
        }
    }

    /** Every record member of a keyed union keys on the same fields (§6.2). */
    private fun keyedMembersAgree(s: Schema, t: TypeRef) {
        val members = s.memberRecords(t)
        val keyed = members.firstOrNull { it.keyFields.isNotEmpty() } ?: return
        val want = keyed.keyFields.sorted()
        val other = members.firstOrNull { it.keyFields.sorted() != want } ?: return
        val has = if (other.keyFields.isEmpty()) "no @key" else "@key (${other.keyFields.sorted().joinToString(", ")})"
        throw SchemaException(0, "union $t: a member has @key (${want.joinToString(", ")}) but another has $has; every record member of a keyed union keys on the same fields")
    }
}

/** The bundled standard library `novafile.dev/std` (proposals 0008 and 0011), the only importable schema. */
internal object StdLibrary {
    const val NAME = "novafile.dev/std"
    private val versions: List<Schema> by lazy {
        listOf("std-0.1.0.novs", "std-0.2.0.novs").map { file ->
            val text = StdLibrary::class.java.getResourceAsStream("/dev/novafile/nova/schema/$file")!!.use { it.readBytes().toString(Charsets.UTF_8) }
            Schema.parse(text)
        }
    }

    fun find(ref: SchemaRef): Schema? = if (ref.name != NAME) null else versions.firstOrNull { it.version?.let(SemVer::parse) == ref.version }
}
