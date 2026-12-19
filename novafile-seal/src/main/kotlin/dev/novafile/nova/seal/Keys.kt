package dev.novafile.nova.seal

import dev.novafile.nova.schema.Issue
import java.security.MessageDigest
import java.util.Base64

/** An error while sealing, unsealing, resolving references or handling keys. Messages never contain a secret. */
sealed class SealException(message: String) : RuntimeException(message) {
    /** The document does not conform to its schema; resolution decides what is classified. */
    class Invalid(val issues: List<Issue>) : SealException("document does not conform to its schema:" + issues.joinToString("") { "\n  $it" })

    /** A sealed value at [path] does not decrypt: wrong key, or a payload that was changed or moved from another place. */
    class Decrypt(val path: String) : SealException(
        "sealed value at $path does not decrypt: wrong key, or the value was changed or moved, or sealed under another data key " +
            "(a branch merged after a rotation; seal it again from its clear value)",
    )

    /** A sealed value is in a place without a class, or opens to a value whose type is not classified. */
    class Unplaced(val path: String) : SealException(
        if (path.isEmpty()) "sealed value in a place without a class" else "sealed value at $path opens to a value whose type is not classified",
    )

    /** No identity unwraps the data key from any `@seal` line. */
    class NoKey : SealException("no identity unwraps the data key of any @seal line")

    /** A malformed `@seal` line, key or payload. */
    class Format(why: String) : SealException("malformed sealed data: $why")

    /** A suite 2 value at [path] names another data key than the document's: [found] instead of [expected]. */
    class OtherKey(val path: String, val found: String, val expected: String) : SealException(
        "sealed value at $path was sealed under another data key ($found; this document's is $expected): a branch merged after a rotation, " +
            "or a value copied from another document; seal it again from its clear value",
    )

    /** A write-only (suite 3) value at [path] that no identity given opens. */
    class WriteOnly(val path: String) : SealException(
        "sealed value at $path was written for the age recipients only; open the document with an age identity, or seal it again with one",
    )

    /** A key provider failed. */
    class Provider(why: String) : SealException("key provider: $why")

    /** A value set at [path] would be stored in clear: the schema does not classify it. */
    class Unclassified(val path: String) : SealException("$path is not classified by the schema, so it would be stored in clear")

    /** A sealed document holds clear values where sealing would seal them: someone without the key may have written them. */
    class Clear(val paths: List<String>) : SealException(
        "${paths.joinToString(", ")} hold(s) a clear value where this sealed document seals values; someone without the key may have written it. " +
            "Check it, then seal it with `nvf seal`",
    )

    /** The document holds sealed values but no `@seal` line, so a new data key would make them unreadable for good. */
    class KeyLost : SealException(
        "the document holds sealed values but no @seal line, so their key is lost; restore the @seal lines (from version control) instead of sealing under a new key",
    )

    /** The path reaches no place for a value. */
    class NoPlace(val path: String) : SealException("$path reaches no place for a value")

    /** An `@file` or `@env` reference could not be fetched or typed; the message names the reference, never its content. */
    class ReferenceFailed(why: String) : SealException(why)
}

/** The text of a key id: `k:` and its bytes in base64url. */
internal fun keyIdText(id: ByteArray): String = "k:" + Base64.getUrlEncoder().withoutPadding().encodeToString(id)

/** A 256-bit data key. Its `toString` never shows the key. */
class DataKey private constructor(private val key: ByteArray) {
    /** A copy of the key's 32 bytes, to wrap them for a recipient. */
    fun bytes(): ByteArray = key.copyOf()

    internal val raw: ByteArray get() = key

    /**
     * A short public name of this key, `k:` and 16 base64url characters of a SHA-256 over it: tools pin it to notice
     * when a document's key was replaced. It reveals nothing about the key.
     */
    fun id(): String = keyIdText(idBytes())

    /** The 12 bytes of [id], which suite 2 payloads carry. */
    internal fun idBytes(): ByteArray =
        MessageDigest.getInstance("SHA-256").apply { update("nova-data-key-id/1\u0000".toByteArray()) }.digest(key).copyOf(Seal.KEY_ID_LEN)

    override fun equals(other: Any?) = other is DataKey && MessageDigest.isEqual(other.key, key)
    override fun hashCode() = key.contentHashCode()
    override fun toString() = "DataKey(…)"

    companion object {
        /** A fresh random key. */
        @JvmStatic
        fun generate() = DataKey(Crypto.random(32))

        /** The key from its 32 bytes. Throws [SealException.Format] otherwise. */
        @JvmStatic
        fun of(bytes: ByteArray): DataKey {
            if (bytes.size != 32) throw SealException.Format("a data key has 32 bytes, not ${bytes.size}")
            return DataKey(bytes.copyOf())
        }
    }
}

/**
 * The data key wrapped for one recipient: one `@seal <kind>[(<params>)] <body> [<label>]` line.
 *
 * @property kind which provider can unwrap it, such as `age`, `psk` or `aws-kms`: lowercase letters, digits and `-`
 * @property params the mechanism's parameters, in order; providers bind them into the wrapped key ([mechanism])
 * @property body the wrapped key, opaque to everything but its provider
 * @property label who it is for, for people reading the header (a public key or key ARN); not used to unwrap
 */
class Stanza(val kind: String, val params: List<Pair<String, String>> = emptyList(), val body: ByteArray = ByteArray(0), val label: String = "") {
    /** The kind with its parameters, as written: `age`, `psk(id=deploy)`. Providers use it as associated data. */
    fun mechanism(): String = if (params.isEmpty()) kind else "$kind(${params.joinToString(",") { (k, v) -> "$k=$v" }})"

    /** The value of parameter [name]. */
    fun param(name: String): String? = params.firstOrNull { it.first == name }?.second

    /** The label for messages: a long one (a post-quantum recipient has about 2000 characters) shortened. */
    fun shortLabel(): String = short(label)

    /** The argument of this stanza's `@seal` line. */
    fun toArg(): String {
        val b = Base64.getEncoder().encodeToString(body)
        return if (label.isEmpty()) "${mechanism()} $b" else "${mechanism()} $b $label"
    }

    override fun equals(other: Any?) =
        other is Stanza && other.kind == kind && other.params == params && other.body.contentEquals(body) && other.label == label

    override fun hashCode() = 31 * (31 * kind.hashCode() + params.hashCode()) + body.contentHashCode()
    override fun toString() = "Stanza(${mechanism()}, ${shortLabel()})"

    companion object {
        /** Parse the argument of a `@seal` line. Throws [SealException.Format]. */
        @JvmStatic
        fun parse(arg: String): Stanza {
            val a = arg.trim()
            val nameEnd = a.indexOfFirst { it == '(' || it.isWhitespace() }.let { if (it < 0) a.length else it }
            val kind = a.substring(0, nameEnd)
            if (kind.isEmpty() || !kind.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }) {
                throw SealException.Format("@seal needs a kind such as `age`: lowercase letters, digits and `-`")
            }
            var rest = a.substring(nameEnd)
            var params = emptyList<Pair<String, String>>()
            if (rest.startsWith("(")) {
                val close = rest.indexOf(')').takeIf { it >= 0 } ?: throw SealException.Format("@seal $kind( is not closed")
                params = parseParams(rest.substring(1, close))
                rest = rest.substring(close + 1)
            }
            if (rest.isNotEmpty() && !rest[0].isWhitespace()) throw SealException.Format("@seal $kind: expected a space before the body")
            val parts = rest.trimStart().split(Regex("\\s"), limit = 2)
            // An empty body writes as nothing, so a missing body reads as empty.
            val body = try {
                Base64.getDecoder().decode(parts[0])
            } catch (e: IllegalArgumentException) {
                throw SealException.Format("@seal body is not base64: ${e.message}")
            }
            return Stanza(kind, params, body, parts.getOrElse(1) { "" }.trim())
        }

        private fun parseParams(text: String): List<Pair<String, String>> {
            val out = ArrayList<Pair<String, String>>()
            for (item in text.split(',').map { it.trim() }.filter { it.isNotEmpty() }) {
                val eq = item.indexOf('=').takeIf { it >= 0 } ?: throw SealException.Format("@seal parameter `$item` is not name=value")
                val name = item.substring(0, eq).trim()
                val value = item.substring(eq + 1).trim()
                val nameOk = name.isNotEmpty() && name.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }
                if (!nameOk || value.isEmpty() || value.any { it.isWhitespace() }) throw SealException.Format("@seal parameter `$item` is malformed")
                if (out.any { it.first == name }) throw SealException.Format("@seal parameter `$name` is repeated")
                out.add(name to value)
            }
            return out
        }
    }
}

/** [text] for messages: kept if short, else its first 20 and last 8 characters. */
fun short(text: String): String {
    val cps = text.codePoints().toArray()
    if (cps.size <= 40) return text
    return String(cps, 0, 20) + "…" + String(cps, cps.size - 8, 8)
}

/** Wraps data keys: the public half of a key provider. */
fun interface Recipient {
    /** The data key wrapped for this recipient. Throws [SealException.Provider] if wrapping fails. */
    fun wrap(key: DataKey): Stanza
}

/** Unwraps data keys: the private half of a key provider. */
fun interface Identity {
    /**
     * The data key in [stanza], or null if the stanza is of another kind or for another recipient. Throws
     * [SealException.Provider] if the stanza is for this identity but unwrapping fails.
     */
    fun unwrap(stanza: Stanza): DataKey?
}

/** Length of an XChaCha20-Poly1305 nonce. */
internal const val NONCE_LEN = 24

/**
 * The `psk` provider: the data key wrapped under a static pre-shared 256-bit key named by an `id` parameter
 * (`@seal psk(id=deploy-2026) <body>`). For machines that hold one shared secret, such as a CI system.
 */
class PskKey(private val id: String, bytes: ByteArray) : Recipient, Identity {
    private val key: DataKey

    init {
        if (id.isEmpty() || !id.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "-_." }) {
            throw SealException.Format("psk id `$id` is not letters, digits, `-`, `_` and `.`")
        }
        key = DataKey.of(bytes)
    }

    override fun wrap(key: DataKey): Stanza {
        val st = Stanza(KIND, listOf("id" to id))
        val nonce = Crypto.random(NONCE_LEN)
        return Stanza(st.kind, st.params, nonce + Crypto.xchachaSeal(this.key.raw, nonce, key.raw, aad(st)))
    }

    override fun unwrap(stanza: Stanza): DataKey? {
        if (stanza.kind != KIND || stanza.param("id") != id) return null
        if (stanza.params.size != 1) throw SealException.Format("@seal ${stanza.mechanism()}: psk takes only `id`")
        if (stanza.body.size < NONCE_LEN) throw SealException.Format("psk: wrapped key is too short")
        val plain = Crypto.xchachaOpen(key.raw, stanza.body.copyOf(NONCE_LEN), stanza.body.copyOfRange(NONCE_LEN, stanza.body.size), aad(stanza))
            ?: throw SealException.Provider("@seal ${stanza.mechanism()}: the key does not unwrap it (another key, or changed parameters)")
        return DataKey.of(plain)
    }

    private fun aad(st: Stanza) = "nova-seal-psk/1\u0000".toByteArray() + st.mechanism().toByteArray()

    override fun toString() = "PskKey($id)"

    companion object {
        /** The stanza kind of keys wrapped under a pre-shared key. */
        const val KIND = "psk"
    }
}
