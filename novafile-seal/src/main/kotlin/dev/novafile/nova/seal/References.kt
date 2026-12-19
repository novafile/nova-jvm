package dev.novafile.nova.seal

import dev.novafile.nova.Directive
import dev.novafile.nova.ListValue
import dev.novafile.nova.MapValue
import dev.novafile.nova.NovaPath
import dev.novafile.nova.RecordValue
import dev.novafile.nova.Reference
import dev.novafile.nova.Segment
import dev.novafile.nova.SetValue
import dev.novafile.nova.StringValue
import dev.novafile.nova.TupleValue
import dev.novafile.nova.Value
import dev.novafile.nova.VariantValue
import dev.novafile.nova.schema.Schema
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/**
 * Where a loader finds what a document refers to (proposal 0013), and the keys of its sealed values (0012). Nothing is
 * fetched unless it is named here.
 *
 * @property identities identities that may unwrap the data key of sealed values
 * @property secretsDir the directory `@file` paths are relative to, such as a mounted secret (`/var/run/secrets/app`);
 *   without one, `@file` references fail
 * @property environment the variables `@env` references read, such as `System.getenv()`; without them, `@env` fails
 */
class Sources @JvmOverloads constructor(
    val identities: List<Identity> = emptyList(),
    val secretsDir: Path? = null,
    val environment: Map<String, String>? = null,
) {
    /**
     * The stored value [v] of a document with [directives], with its sealed values opened and its references fetched,
     * ready for resolution against [schema]. Throws [SealException].
     */
    fun open(directives: List<Directive>, v: Value, schema: Schema): Value {
        val st = Seal.stanzas(directives)
        // With @seal lines and nothing sealed, someone may have replaced every secret: unseal checks.
        // The identities also open write-only values (proposal 0012.4.4).
        val opened = if (st.isEmpty() && !v.containsSealed()) v else Seal.unsealWith(v, schema, Seal.unwrapKey(st, identities), identities)
        return References.resolve(opened, schema, ::fetch)
    }

    companion object {
        /**
         * The sources a process configures through its environment, as `nvf` reads them: identities from `NOVA_IDENTITY`
         * (an age identity, or the path of an identity file) and a passphrase from `NOVA_PASSPHRASE` or
         * `NOVA_PASSPHRASE_FILE` (`NOVA_PASSPHRASE_PATH`); `@file` under `NOVA_SECRETS_DIR`; `@env` from [env]. The user's
         * own identity file is never read implicitly: a process gets a key only when it is given one. Throws
         * [SealException] for an identity that does not parse or a file that cannot be read.
         */
        @JvmStatic
        @JvmOverloads
        fun fromEnvironment(env: Map<String, String> = System.getenv()): Sources {
            val identities = ArrayList<Identity>()
            env["NOVA_IDENTITY"]?.takeIf { it.isNotBlank() }?.let { v ->
                val text = if (v.contains("AGE-SECRET-KEY-")) v else read(Path.of(v.trim()), "NOVA_IDENTITY")
                identities.add(AgeIdentity.parse(text))
            }
            val passphrase = env["NOVA_PASSPHRASE"]?.takeIf { it.isNotEmpty() }
                ?: (env["NOVA_PASSPHRASE_FILE"] ?: env["NOVA_PASSPHRASE_PATH"])?.takeIf { it.isNotBlank() }?.let {
                    References.withoutNewline(read(Path.of(it.trim()), "NOVA_PASSPHRASE_FILE"))
                }
            passphrase?.let { identities.add(PassphraseKey(it)) }
            val secrets = env["NOVA_SECRETS_DIR"]?.takeIf { it.isNotBlank() }?.let { Path.of(it.trim()) }
            return Sources(identities, secrets, env)
        }

        /** The text of the key file [p] that environment variable [name] names; the message never shows the content. */
        private fun read(p: Path, name: String): String = try {
            Files.readString(p)
        } catch (e: IOException) {
            throw SealException.Provider("$name: cannot read the file it names (${e.javaClass.simpleName})")
        }
    }

    /** The text [r] refers to, from the secrets directory or the environment. Throws [IOException] saying why, never the content. */
    fun fetch(r: Reference): String = when (r) {
        is Reference.Env -> {
            val env = environment ?: throw IOException("the loader does not read the environment")
            env[r.name] ?: throw IOException("is not set")
        }
        is Reference.File -> References.readUnder(secretsDir ?: throw IOException("the loader has no secrets directory"), r.path)
    }
}

/** `@file` and `@env` references (proposal 0013): values fetched at load time, from a mounted secret or the environment. */
object References {
    /** Environment variables that hold nova's own keys: a reference to one would put a key into the configuration. */
    private val OWN_KEYS = setOf("NOVA_IDENTITY", "NOVA_PASSPHRASE", "NOVA_PASSPHRASE_FILE", "NOVA_PASSPHRASE_PATH", "NOVA_REDACT_KEY")

    /** The largest file an `@file` reference reads. */
    const val MAX_FILE = 1L shl 20

    /**
     * The text of the file [rel] under [root]. Both are resolved through symlinks and the file must stay inside [root]:
     * Kubernetes links a mounted secret's keys through `..data` inside the mount, which passes; a link out does not.
     */
    @JvmStatic
    fun readUnder(root: Path, rel: String): String {
        fun why(e: IOException) = if (e is NoSuchFileException) "NotFound" else e.javaClass.simpleName
        val base = try {
            root.toRealPath()
        } catch (e: IOException) {
            throw IOException("the secrets directory cannot be opened (${why(e)})")
        }
        val file = try {
            base.resolve(rel).toRealPath()
        } catch (e: IOException) {
            throw IOException("cannot be opened (${why(e)})")
        }
        if (!file.startsWith(base)) throw IOException("leads out of the secrets directory")
        val bytes = try {
            Files.newInputStream(file).use { it.readNBytes((MAX_FILE + 1).toInt()) }
        } catch (e: IOException) {
            throw IOException("cannot be read (${why(e)})")
        }
        if (bytes.size > MAX_FILE) throw IOException("is larger than $MAX_FILE bytes")
        return Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    }

    /** [text] without one trailing line feed (and a carriage return before it): files and editors usually add one. */
    @JvmStatic
    fun withoutNewline(text: String): String = text.removeSuffix("\n").let { if (it.length < text.length) it.removeSuffix("\r") else it }

    /** The references in [v], in document order, each once. */
    @JvmStatic
    fun references(v: Value): List<Reference> {
        val out = LinkedHashSet<Reference>()
        fun visit(x: Value) {
            x.asReference()?.let {
                out.add(it)
                return
            }
            when (x) {
                is RecordValue -> x.fields.values.forEach(::visit)
                is ListValue -> x.items.forEach(::visit)
                is TupleValue -> x.items.forEach(::visit)
                is SetValue -> x.items.forEach(::visit)
                is MapValue -> x.entries.forEach { (k, y) -> visit(k); visit(y) }
                is VariantValue -> x.payload?.let(::visit)
                else -> {}
            }
        }
        visit(v)
        return out.toList()
    }

    /**
     * [v] with every `@file` and `@env` reference replaced by what [fetch] returns for it, without one trailing newline.
     * With a schema, the text becomes a value of the type at its place ([Document.inputValue]): `8080` is an int for a
     * `u16`, and stays text for a `string`. Without one, it is a string. Throws [SealException.ReferenceFailed] naming
     * the reference, never the fetched content, and [SealException.Invalid] if the document does not conform.
     */
    @JvmStatic
    fun resolve(v: Value, schema: Schema?, fetch: (Reference) -> String): Value {
        if (!v.containsReferences()) return v
        // The stored document must conform before anything is fetched, and after: a fetched value that does not fit its
        // type would leave a document whose values cannot be classified, with the fetched secrets in it.
        fun validate(x: Value) = schema?.validate(x)?.takeIf { it.isNotEmpty() }?.let { throw SealException.Invalid(it) }
        validate(v)
        val out = walk(v, ArrayList(), schema, fetch)
        validate(out)
        return out
    }

    private fun walk(v: Value, at: MutableList<Segment>, schema: Schema?, fetch: (Reference) -> String): Value {
        v.asReference()?.let { r ->
            val path = NovaPath(at.toList())
            fun fail(why: String): Nothing = throw SealException.ReferenceFailed("${r.text()} at $path: $why")
            r.problem()?.let(::fail)
            if (r is Reference.Env && r.name in OWN_KEYS) fail("names one of nova's own keys, which must not become configuration")
            val fetched = try {
                fetch(r)
            } catch (e: IOException) {
                fail(e.message ?: "cannot be fetched")
            }
            val text = withoutNewline(fetched)
            val got = if (schema != null) Document.inputValue(schema, path, text) else StringValue(text)
            // Fetched text is a value, never another reference or a sealed value.
            if (got.containsReferences() || got.containsSealed()) fail("fetched text that is itself a reference or a sealed value")
            return got
        }
        fun <T> under(seg: Segment, f: () -> T): T {
            at.add(seg)
            try {
                return f()
            } finally {
                at.removeAt(at.size - 1)
            }
        }
        return when (v) {
            is RecordValue -> RecordValue(LinkedHashMap<String, Value>().apply { v.fields.forEach { (k, x) -> put(k, under(Segment.Field(k)) { walk(x, at, schema, fetch) }) } })
            is ListValue -> ListValue(v.items.mapIndexed { i, x -> under(Segment.Index(i.toLong())) { walk(x, at, schema, fetch) } })
            is TupleValue -> TupleValue(v.items.mapIndexed { i, x -> under(Segment.Index(i.toLong())) { walk(x, at, schema, fetch) } })
            is MapValue -> MapValue(
                v.entries.map { (k, x) ->
                    if (k.containsReferences()) throw SealException.ReferenceFailed("a map key at ${NovaPath(at.toList())} is a reference")
                    k to under(Segment.Key(k)) { walk(x, at, schema, fetch) }
                },
            )
            is SetValue -> if (v.items.any { it.containsReferences() }) throw SealException.ReferenceFailed("a set element at ${NovaPath(at.toList())} is a reference") else v
            // A variant's payload has no path of its own: its text stays a string.
            is VariantValue -> v.payload?.let { VariantValue(v.tag, walk(it, at, null, fetch)) } ?: v
            else -> v
        }
    }
}
