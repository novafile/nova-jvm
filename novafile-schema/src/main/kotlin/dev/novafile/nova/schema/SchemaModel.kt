package dev.novafile.nova.schema

import dev.novafile.nova.DecimalValue
import dev.novafile.nova.IntValue
import dev.novafile.nova.NovaPath
import dev.novafile.nova.NovaText
import dev.novafile.nova.RationalValue
import dev.novafile.nova.Scalars
import dev.novafile.nova.Value
import java.math.BigInteger
import java.text.BreakIterator

/** Integer types, range-limited by name (§6.1). */
enum class IntKind(val lo: BigInteger, val hi: BigInteger) {
    INT(BigInteger.ONE.shiftLeft(127).negate(), BigInteger.ONE.shiftLeft(127) - BigInteger.ONE),
    I8(BigInteger.valueOf(Byte.MIN_VALUE.toLong()), BigInteger.valueOf(Byte.MAX_VALUE.toLong())),
    I16(BigInteger.valueOf(Short.MIN_VALUE.toLong()), BigInteger.valueOf(Short.MAX_VALUE.toLong())),
    I32(BigInteger.valueOf(Int.MIN_VALUE.toLong()), BigInteger.valueOf(Int.MAX_VALUE.toLong())),
    I64(BigInteger.valueOf(Long.MIN_VALUE), BigInteger.valueOf(Long.MAX_VALUE)),
    U8(BigInteger.ZERO, BigInteger.valueOf(255)),
    U16(BigInteger.ZERO, BigInteger.valueOf(65_535)),
    U32(BigInteger.ZERO, BigInteger.valueOf(4_294_967_295)),
    U64(BigInteger.ZERO, BigInteger.ONE.shiftLeft(64) - BigInteger.ONE),
    ;

    val typeName: String get() = name.lowercase()

    companion object {
        fun of(name: String) = entries.firstOrNull { it.typeName == name }
    }
}

/** The shape of a type (§6.1); [TypeRef] adds nullability and constraints. */
sealed interface TypeKind {
    data object AnyType : TypeKind
    data object NullType : TypeKind
    data object BoolType : TypeKind
    data class IntType(val kind: IntKind) : TypeKind
    data object FloatType : TypeKind
    data object DecimalType : TypeKind
    data object RationalType : TypeKind
    data object StringType : TypeKind
    data object BytesType : TypeKind
    data object TimestampType : TypeKind
    data object DurationType : TypeKind
    data class ListType(val element: TypeRef) : TypeKind
    data class SetType(val element: TypeRef) : TypeKind
    data class MapType(val key: TypeRef, val value: TypeRef) : TypeKind
    data class TupleType(val items: List<TypeRef>) : TypeKind
    data class NamedType(val name: String) : TypeKind
    data class LiteralType(val text: String) : TypeKind
    data class UnionType(val members: List<TypeRef>) : TypeKind
}

/** What `@len` counts in a string. */
enum class LenUnit {
    SCALARS, UTF8, UTF16, GRAPHEMES;

    val unitName: String get() = name.lowercase()

    fun measure(s: String): Int = when (this) {
        SCALARS -> s.codePointCount(0, s.length)
        UTF8 -> s.toByteArray(Charsets.UTF_8).size
        UTF16 -> s.length
        // shortcut: BreakIterator follows extended grapheme clusters (UAX #29) from JDK 20 on; older JDKs
        // split some emoji sequences. Use ICU4J if graphemes must be exact on JDK 17.
        GRAPHEMES -> BreakIterator.getCharacterInstance().run {
            setText(s)
            var n = 0
            while (next() != BreakIterator.DONE) n++
            n
        }
    }

    companion object {
        fun of(name: String) = entries.firstOrNull { it.unitName == name }
    }
}

/**
 * The class of a value (proposal 0009): `@personal` data about people, or a `@secret` such as a password or key.
 * Classified values are redacted by tools and sealed (proposal 0012); `@secret` is the stronger class.
 */
enum class Classification {
    PERSONAL,
    SECRET,
    ;

    /** The attribute name, `personal` or `secret`. */
    val className: String get() = name.lowercase()

    companion object {
        fun of(name: String) = entries.firstOrNull { it.className == name }

        /** The stronger of [a] and [b]. */
        internal fun max(a: Classification?, b: Classification?): Classification? = if (a == null || (b != null && b > a)) b else a
    }
}

/**
 * `@range`, `@len` and `@pattern` (§6.1), and the type's class (proposal 0009). Bounds of `@range` are exact
 * numbers (int, decimal or rational).
 */
data class Constraints(
    val range: Pair<Value?, Value?>? = null,
    val len: Pair<Long?, Long?>? = null,
    val lenUnit: LenUnit = LenUnit.SCALARS,
    val pattern: IRegexp? = null,
    val classification: Classification? = null,
) {
    /** Whether no value constraint is set; the class is not one. */
    val isEmpty get() = range == null && len == null && pattern == null
}

/** A type with its nullability and constraints. */
data class TypeRef(val kind: TypeKind, val nullable: Boolean = false, val constraints: Constraints = Constraints()) {
    /** The long form, as the canonical schema text writes it (§6.6). */
    override fun toString(): String = SchemaText.type(this)
}

/** A record field. */
data class FieldDef(
    val name: String,
    val type: TypeRef,
    val optional: Boolean = false,
    val default: Value? = null,
    val key: Boolean = false,
    val id: Int? = null,
    val deprecated: Boolean = false,
)

/** `@together`, `@one_of`, `@any_of`. */
enum class RuleKind(val ruleName: String, val expected: String) {
    TOGETHER("together", "all or none"),
    ONE_OF("one_of", "exactly 1"),
    ANY_OF("any_of", "at least 1"),
    ;

    fun allows(present: Int, total: Int) = when (this) {
        TOGETHER -> present == 0 || present == total
        ONE_OF -> present == 1
        ANY_OF -> present >= 1
    }

    companion object {
        fun of(name: String) = entries.firstOrNull { it.ruleName == name }
    }
}

data class RecordRule(val kind: RuleKind, val fields: List<String>) {
    override fun toString() = "@${kind.ruleName}(${fields.joinToString(", ")})"
}

/** A definition: `record`, `enum` or `type` alias. */
sealed interface Def {
    data class Record(
        val fields: List<FieldDef>,
        val open: Boolean = false,
        val rules: List<RecordRule> = emptyList(),
        /** The class of every value of this record (proposal 0009): `record R @secret:`. */
        val classification: Classification? = null,
    ) : Def {
        fun field(name: String) = fields.firstOrNull { it.name == name }
        val keyFields: List<String> get() = fields.filter { it.key }.map { it.name }
    }

    data class Enum(
        val variants: List<VariantDef>,
        /** The class of every value of this enum (proposal 0009): `enum E @personal:`. */
        val classification: Classification? = null,
    ) : Def
    data class Alias(val type: TypeRef) : Def
}

data class VariantDef(val name: String, val payload: TypeRef? = null, val id: Int? = null)

/** A classified value (proposal 0009): where it is, and its class. A mark may lie below another; the outer class then applies too. */
data class ClassMark(val path: NovaPath, val classification: Classification)

/**
 * A classified value of a stored document: its [path] in the value, its [stable] path, which names list and set
 * elements by their single `@key` field (`[id=api]`) or as `[*]` and so survives inserts and reorders, and its class.
 * Sealed values are bound to their stable path (proposal 0012).
 */
data class StablePlace(val path: NovaPath, val stable: NovaPath, val classification: Classification)

/** A parsed schema (§6). Definitions keep their written order; imported ones are qualified `alias.Name`. */
class Schema internal constructor(
    val name: String?,
    val version: String?,
    val root: TypeRef?,
    val defs: Map<String, Def>,
    internal val imported: Map<String, Def>,
    /** Imports as `alias` to `name@version#fingerprint`. */
    internal val importRefs: List<Pair<String, String>>,
) {
    /** `name@version`, if the schema declares one. */
    val reference: String? get() = if (name != null && version != null) "$name@$version" else null

    fun def(name: String): Def? = defs[name] ?: imported[name]

    /** Follow aliases from [t] to a type that is not an alias, and its definition if it names a record or enum. */
    internal fun deref(t: TypeRef): Pair<TypeRef, Def?> {
        var cur = t
        repeat(64) {
            val k = cur.kind as? TypeKind.NamedType ?: return cur to null
            when (val d = def(k.name)) {
                is Def.Alias -> cur = d.type
                null -> return cur to null
                else -> return cur to d
            }
        }
        return cur to null
    }

    /** The class of definition [name], from its head (`record R @secret:`). */
    internal fun defClass(name: String): Classification? = when (val d = def(name)) {
        is Def.Record -> d.classification
        is Def.Enum -> d.classification
        else -> null
    }

    /**
     * The class a value resolved against [t] gets before any enclosing value counts: the classes on [t] and on each
     * alias of its chain, and the class of the record or enum the chain ends at. Union members count only when the
     * value resolves through them.
     */
    internal fun nodeClass(t: TypeRef): Classification? = aliasChain(t).fold(null as Classification?) { acc, link ->
        val def = (link.kind as? TypeKind.NamedType)?.let { defClass(it.name) }
        Classification.max(acc, Classification.max(link.constraints.classification, def))
    }

    /** The strongest class [t] can give a value, through aliases and union members. */
    internal fun typeClass(t: TypeRef): Classification? {
        val seen = HashSet<String>()
        val todo = arrayListOf(t)
        var c: Classification? = null
        while (todo.isNotEmpty()) {
            val cur = todo.removeAt(todo.size - 1)
            c = Classification.max(c, cur.constraints.classification)
            when (val k = cur.kind) {
                is TypeKind.UnionType -> todo.addAll(k.members)
                is TypeKind.NamedType -> if (seen.add(k.name)) {
                    c = Classification.max(c, defClass(k.name))
                    (def(k.name) as? Def.Alias)?.let { todo.add(it.type) }
                }
                else -> {}
            }
        }
        return c
    }

    /** Whether any type or definition of this schema, imported ones included, has a class. */
    fun hasClasses(): Boolean {
        fun any(t: TypeRef): Boolean = t.constraints.classification != null || when (val k = t.kind) {
            is TypeKind.ListType -> any(k.element)
            is TypeKind.SetType -> any(k.element)
            is TypeKind.MapType -> any(k.key) || any(k.value)
            is TypeKind.TupleType -> k.items.any(::any)
            is TypeKind.UnionType -> k.members.any(::any)
            else -> false
        }
        return root?.let(::any) == true || (defs + imported).values.any { d ->
            when (d) {
                is Def.Record -> d.classification != null || d.fields.any { any(it.type) }
                is Def.Enum -> d.classification != null || d.variants.any { v -> v.payload?.let(::any) == true }
                is Def.Alias -> any(d.type)
            }
        }
    }

    /**
     * The declared type at a concrete path below the root type (fields and indices), or null. Below a union, the
     * first member the segment fits is followed.
     */
    fun typeAt(path: NovaPath): TypeRef? {
        var cur = root ?: return null
        for (seg in path.segments) cur = step(cur, seg, HashSet()) ?: return null
        return cur
    }

    private fun step(t: TypeRef, seg: dev.novafile.nova.Segment, seen: MutableSet<String>): TypeRef? {
        (t.kind as? TypeKind.NamedType)?.let { if (!seen.add(it.name)) return null }
        val (rt, d) = deref(t)
        val k = rt.kind
        return when {
            seg is dev.novafile.nova.Segment.Field && d is Def.Record -> d.field(seg.name)?.type
            k is TypeKind.UnionType -> k.members.firstNotNullOfOrNull { step(it, seg, seen) }
            (seg is dev.novafile.nova.Segment.Field || seg is dev.novafile.nova.Segment.Key) && k is TypeKind.MapType -> k.value
            k is TypeKind.ListType && seg !is dev.novafile.nova.Segment.Field -> k.element
            k is TypeKind.SetType && seg !is dev.novafile.nova.Segment.Field -> k.element
            seg is dev.novafile.nova.Segment.Index && k is TypeKind.TupleType -> k.items.getOrNull(seg.index.toInt())
            k == TypeKind.AnyType -> TypeRef(TypeKind.AnyType)
            else -> null
        }
    }

    /**
     * Resolve [value] like [resolve] and return its classified values too (proposal 0009): the path of every value a
     * `@personal` or `@secret` type classifies. Throws [SchemaViolationException].
     */
    fun classify(value: Value): Pair<Value, List<ClassMark>> = classified(value, Resolver.Pass.RESOLVE).let { (v, m) -> v to m }

    /** The classified paths of the stored [value] in its own coordinates, nothing converted. Throws [SchemaViolationException]. */
    fun classifySource(value: Value): List<ClassMark> = classified(value, Resolver.Pass.VALIDATE).second

    /** The classified values of the stored [value] with their stable paths (see [StablePlace]). Throws [SchemaViolationException]. */
    fun classifyStable(value: Value): List<StablePlace> {
        val source = classifySource(value)
        val stable = classified(value, Resolver.Pass.STABLE).second
        check(source.size == stable.size) { "both passes walk the value in the same order" }
        return source.zip(stable) { a, b -> StablePlace(a.path, b.path, a.classification) }
    }

    private fun classified(value: Value, pass: Resolver.Pass): Pair<Value, List<ClassMark>> {
        val (out, issues, marks) = Resolver(this, pass).runClassified(value, target(null))
        if (issues.isNotEmpty()) throw SchemaViolationException(issues)
        return out to marks
    }

    /** [t] and the alias targets it passes through, in order. */
    internal fun aliasChain(t: TypeRef): List<TypeRef> {
        val chain = arrayListOf(t)
        var cur = t
        while (chain.size <= 64) {
            val k = cur.kind as? TypeKind.NamedType ?: break
            val d = def(k.name) as? Def.Alias ?: break
            chain.add(d.type)
            cur = d.type
        }
        return chain
    }

    /** Whether alias [name] reaches itself through aliases and unions only (§6.1); the name on the cycle. */
    internal fun aliasCycle(name: String, t: TypeRef): String? {
        val seen = HashSet<String>()
        fun reach(t: TypeRef): String? = when (val k = t.kind) {
            is TypeKind.NamedType -> when {
                k.name == name -> k.name
                !seen.add(k.name) -> null
                else -> (def(k.name) as? Def.Alias)?.let { reach(it.type) }
            }
            is TypeKind.UnionType -> k.members.firstNotNullOfOrNull { reach(it) }
            else -> null
        }
        return reach(t)
    }

    /** The record definitions [t] can resolve to, through aliases and unions. */
    internal fun memberRecords(t: TypeRef, seen: MutableSet<String> = HashSet()): List<Def.Record> {
        val n = (t.kind as? TypeKind.NamedType)?.name
        if (n != null && !seen.add(n)) return emptyList()
        val (rt, d) = deref(t)
        return when {
            d is Def.Record -> listOf(d)
            rt.kind is TypeKind.UnionType -> (rt.kind as TypeKind.UnionType).members.flatMap { memberRecords(it, seen) }
            else -> emptyList()
        }
    }

    /** The `@key` fields of the records a list element of type [t] can be (§6.2). */
    internal fun keyFieldsOf(t: TypeRef): List<String> = memberRecords(t).map { it.keyFields }.firstOrNull { it.isNotEmpty() } ?: emptyList()

    /**
     * Resolve [value] against the root type, or against definition [type] if given (§6.3): conversions and
     * defaults applied. Throws [SchemaViolationException] listing every issue.
     */
    @JvmOverloads
    fun resolve(value: Value, type: String? = null): Value = checked(value, type, Resolver.Pass.RESOLVE)

    /** Every issue of [value] against the root type or definition [type] (§6.4); empty if it is valid. */
    @JvmOverloads
    fun validate(value: Value, type: String? = null): List<Issue> = Resolver(this, Resolver.Pass.VALIDATE).run(value, target(type)).second

    /**
     * Resolve one configuration layer (§6.4, partial): every field is optional, no defaults are filled in and
     * record rules are not checked. Throws [SchemaViolationException].
     */
    @JvmOverloads
    fun resolvePartial(value: Value, type: String? = null): Value = checked(value, type, Resolver.Pass.PARTIAL)

    /**
     * Check a document's `@schema` reference against this schema (§6.7): the names must be equal, this version
     * must be able to read data written against the referenced one, and a fingerprint, if given for the same
     * version, must match. Returns the problem, or null if the reference is acceptable.
     */
    fun checkReference(reference: String): String? {
        val ref = try {
            SchemaRef.parse(reference)
        } catch (e: IllegalArgumentException) {
            return e.message
        }
        val n = name ?: return "the schema is anonymous and cannot accept @schema $reference"
        val v = SemVer.parse(version!!)
        return when {
            ref.name != n -> "the document is written against ${ref.name}, not $n"
            !Compatibility.canRead(v, ref.version) -> "schema $n@$v cannot read data written against ${ref.version}"
            ref.fingerprint != null && v == ref.version && ref.fingerprint != fingerprint() -> "fingerprint mismatch: the document pins #${ref.fingerprint}, the schema is #${fingerprint()}"
            else -> null
        }
    }

    /** Check the `@schema` directive of [document], if any, then [resolve] its value. Throws [SchemaViolationException]. */
    @JvmOverloads
    fun resolve(document: dev.novafile.nova.NovaDocument, type: String? = null): Value {
        document.directives.firstOrNull { it.name == "schema" }?.let { d ->
            checkReference(d.argument)?.let { throw SchemaViolationException(listOf(Issue(dev.novafile.nova.NovaPath.ROOT, "@schema: $it"))) }
        }
        return resolve(document.value, type)
    }

    private fun checked(value: Value, type: String?, pass: Resolver.Pass): Value {
        val (out, issues) = Resolver(this, pass).run(value, target(type))
        if (issues.isNotEmpty()) throw SchemaViolationException(issues)
        return out
    }

    private fun target(type: String?): TypeRef = when {
        type != null -> {
            require(def(type) != null) { "schema has no definition $type" }
            TypeRef(TypeKind.NamedType(type))
        }
        else -> root ?: throw SchemaViolationException(listOf(Issue(dev.novafile.nova.NovaPath.ROOT, "schema has no @root")))
    }

    /**
     * The positional profile (SPEC §4.12) for record streams written against this schema, whose `@root` must be a
     * list. Throws [IllegalArgumentException] otherwise.
     */
    fun positional(): dev.novafile.nova.PositionalCodec = Positional(this)

    /** The canonical schema text (§6.6). */
    fun canonicalText(): String = SchemaText.canonical(this)

    /** The fingerprint (§6.6): the first 16 hex digits of the revision of the canonical text as a string value. */
    fun fingerprint(): String = dev.novafile.nova.StringValue(canonicalText()).revision().removePrefix("sha256:").take(16)

    companion object {
        /** Parse a schema (§6.1). Throws [SchemaException]. */
        @JvmStatic
        fun parse(text: String): Schema = SchemaParser(text).parse()
    }
}

/** A schema that is not well-formed. */
class SchemaException(val line: Int, val reason: String) : RuntimeException(if (line > 0) "line $line: $reason" else reason)

/** Number text for messages: as the bound or value is written. */
internal fun numText(v: Value): String = when (v) {
    is IntValue -> v.value.toString()
    is DecimalValue -> Scalars.decimalText(v)
    is RationalValue -> v.value.toString()
    else -> NovaText.flow(v)
}
