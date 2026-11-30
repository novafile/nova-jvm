package dev.novafile.nova.schema

import java.util.concurrent.ConcurrentHashMap

/**
 * Declares the schema NOVA input for this class must satisfy. NOVA readers that honour it (the Spring converters)
 * check the document's `@schema` reference, resolve the document against [value] before binding (§6.3, so
 * `status: active` becomes `!active` and defaults are filled in), and reject it with every issue and its path.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class NovaSchema(
    /** Classpath resource of the `.novs` schema, e.g. `schemas/infrastructure.novs`. */
    val value: String,
    /** The definition to resolve against; the schema's `@root` if empty. */
    val type: String = "",
)

/** Schemas loaded from the classpath, parsed once per resource. */
object ClasspathSchemas {
    private val cache = ConcurrentHashMap<Pair<ClassLoader, String>, Schema>()

    /** The schema at classpath [resource]. Throws [IllegalArgumentException] if it is missing, [SchemaException] if it is invalid. */
    @JvmStatic
    @JvmOverloads
    fun load(resource: String, loader: ClassLoader = ClasspathSchemas::class.java.classLoader): Schema =
        cache.computeIfAbsent(loader to resource.removePrefix("/")) { (l, r) ->
            val text = l.getResourceAsStream(r)?.use { it.readBytes().toString(Charsets.UTF_8) }
                ?: throw IllegalArgumentException("schema resource $r not found on the classpath")
            Schema.parse(text)
        }

    /** The [NovaSchema] declared on [type], with its loaded schema, or null. */
    @JvmStatic
    fun of(type: Class<*>): Pair<Schema, String?>? {
        val a = type.getAnnotation(NovaSchema::class.java) ?: return null
        return load(a.value, type.classLoader ?: ClasspathSchemas::class.java.classLoader) to a.type.ifEmpty { null }
    }
}
