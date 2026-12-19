package dev.novafile.nova.seal

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.util.Base64

/**
 * The `argon2id` provider: the data key wrapped under a key derived from a passphrase, with the cost and salt in the
 * stanza: `@seal argon2id(m=65536,t=3,p=4,salt=…) <body>`. Both wraps (with a fresh salt) and unwraps.
 */
class PassphraseKey(passphrase: String) : Recipient, Identity {
    private val passphrase: ByteArray

    init {
        if (passphrase.isEmpty()) throw SealException.Format("the passphrase is empty")
        this.passphrase = passphrase.toByteArray(Charsets.UTF_8)
    }

    override fun wrap(key: DataKey): Stanza {
        val salt = Base64.getEncoder().encodeToString(Crypto.random(SALT_LEN))
        val st = Stanza(KIND, listOf("m" to "65536", "t" to "3", "p" to "4", "salt" to salt))
        val kek = derive(st)
        val nonce = Crypto.random(NONCE_LEN)
        return Stanza(st.kind, st.params, nonce + Crypto.xchachaSeal(kek, nonce, key.raw, aad(st)))
    }

    override fun unwrap(stanza: Stanza): DataKey? {
        if (stanza.kind != KIND) return null
        if (stanza.body.size < NONCE_LEN) throw SealException.Format("argon2id: wrapped key is too short")
        val kek = derive(stanza)
        val plain = Crypto.xchachaOpen(kek, stanza.body.copyOf(NONCE_LEN), stanza.body.copyOfRange(NONCE_LEN, stanza.body.size), aad(stanza))
            ?: throw SealException.Provider("@seal ${stanza.mechanism()}: the passphrase does not unwrap it")
        return DataKey.of(plain)
    }

    /** The key derived for [st]'s parameters, checked against the limits so a header can neither weaken nor exhaust it. */
    private fun derive(st: Stanza): ByteArray {
        fun bad(why: String) = SealException.Format("@seal ${st.mechanism()}: $why")
        if (st.params.map { it.first }.sorted() != listOf("m", "p", "salt", "t")) throw bad("argon2id takes exactly m, t, p and salt")
        fun number(name: String, min: Int, max: Int): Int {
            val n = st.param(name)!!.toIntOrNull()?.takeIf { it >= 0 } ?: throw bad("`$name` is not a number")
            if (n < min || n > max) throw bad("`$name` must be between $min and $max")
            return n
        }
        val m = number("m", 19_456, 262_144)
        val t = number("t", 2, 8)
        val p = number("p", 1, 8)
        val salt = try {
            Base64.getDecoder().decode(st.param("salt"))
        } catch (_: IllegalArgumentException) {
            throw bad("`salt` is not base64")
        }
        if (salt.size !in SALT_LEN..64) throw bad("`salt` must have 16 to 64 bytes")
        val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withMemoryAsKB(m)
            .withIterations(t)
            .withParallelism(p)
            .withSalt(salt)
            .build()
        return ByteArray(32).also { Argon2BytesGenerator().apply { init(params) }.generateBytes(passphrase, it) }
    }

    private fun aad(st: Stanza) = "nova-seal-argon2id/1\u0000".toByteArray() + st.mechanism().toByteArray()

    override fun toString() = "PassphraseKey(…)"

    companion object {
        /** The stanza kind of keys wrapped under a passphrase. */
        const val KIND = "argon2id"

        private const val SALT_LEN = 16
    }
}
