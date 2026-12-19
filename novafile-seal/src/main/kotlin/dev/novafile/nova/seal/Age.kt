package dev.novafile.nova.seal

import org.bouncycastle.crypto.digests.SHA3Digest
import org.bouncycastle.crypto.digests.SHAKEDigest
import org.bouncycastle.crypto.kems.MLKEMExtractor
import org.bouncycastle.crypto.kems.MLKEMGenerator
import org.bouncycastle.crypto.params.MLKEMParameters
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters
import org.bouncycastle.math.ec.rfc7748.X25519
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * An age recipient (age-encryption.org/v1): wraps the data key as a small age file, an `@seal age` line.
 * Post-quantum (`age1pq1…`, hybrid ML-KEM-768 + X25519) or X25519 (`age1…`, kept for existing keys).
 */
class AgeRecipient private constructor(private val text: String, internal val pq: ByteArray?, internal val x25519: ByteArray?) : Recipient {
    /** Whether this is a post-quantum recipient. */
    val postQuantum: Boolean get() = pq != null

    override fun wrap(key: DataKey): Stanza = Stanza(KIND, emptyList(), Age.encrypt(this, key.raw), text)

    /** The `age1…` text of the recipient. */
    override fun toString() = text

    override fun equals(other: Any?) = other is AgeRecipient && other.text == text
    override fun hashCode() = text.hashCode()

    companion object {
        /** The stanza kind of keys wrapped with age. */
        const val KIND = "age"

        /** The recipient in [text]. Throws [SealException.Provider] if it is not an age recipient. */
        @JvmStatic
        fun parse(text: String): AgeRecipient {
            val s = text.trim()
            fun bad(why: String) = SealException.Provider("not an age recipient: $why")
            return if (s.startsWith("age1pq1")) {
                val (hrp, data) = Bech32.decode(s) ?: throw bad("invalid Bech32 encoding")
                if (hrp != "age1pq") throw bad("incorrect HRP")
                if (data.size != XWing.PK) throw bad("invalid recipient")
                // No native identity produces a low-order X25519 key; age refuses such recipients.
                if (!X25519.calculateAgreement(ByteArray(32) { 7 }, 0, data, XWing.PK - 32, ByteArray(32), 0)) throw bad("non-contributory X25519 recipient key")
                AgeRecipient(Bech32.encode("age1pq", data), data, null)
            } else {
                val (hrp, data) = Bech32.decode(s) ?: throw bad("invalid Bech32 encoding")
                if (hrp != "age") throw bad("incorrect HRP")
                if (data.size != 32) throw bad("incorrect pubkey length")
                AgeRecipient(Bech32.encode("age", data), null, data)
            }
        }

        internal fun ofPq(pk: ByteArray) = AgeRecipient(Bech32.encode("age1pq", pk), pk, null)
        internal fun ofX25519(pk: ByteArray) = AgeRecipient(Bech32.encode("age", pk), null, pk)

        /**
         * The recipients of a recipients file (proposal 0012): age public keys, one per line, `#` starting a comment,
         * each kept once. Throws [IllegalArgumentException] `line N: why` for a line that is not an age recipient or
         * that holds a secret key; the message never repeats the line.
         */
        @JvmStatic
        fun parseRecipients(text: String): List<AgeRecipient> {
            val out = LinkedHashSet<AgeRecipient>()
            text.lines().forEachIndexed { i, line ->
                require(!line.contains("AGE-SECRET-KEY-")) {
                    "line ${i + 1}: a secret key; the recipients file lists public keys (age1…) only. Remove it, and treat that key as exposed"
                }
                val key = line.substringBefore('#').trim()
                if (key.isEmpty()) return@forEachIndexed
                out.add(
                    try {
                        parse(key)
                    } catch (_: SealException) {
                        throw IllegalArgumentException("line ${i + 1}: not an age recipient (age1…)")
                    },
                )
            }
            return out.toList()
        }
    }
}

/** One or more age identities, as in an age identity file. Its `toString` never shows a key. */
class AgeIdentity private constructor(private val keys: List<Key>) : Identity {
    internal sealed interface Key {
        /** The recipient of this key. */
        fun recipient(): AgeRecipient

        /** The 16-byte file key in [stanza], or null if the stanza is not for this key. */
        fun unwrap(stanza: Age.HeaderStanza): ByteArray?
    }

    internal class PqKey(seed: ByteArray) : Key {
        private val xwing = XWing.Decapsulation(seed)
        override fun recipient() = AgeRecipient.ofPq(xwing.pk)
        override fun unwrap(stanza: Age.HeaderStanza): ByteArray? {
            if (stanza.tag != "mlkem768x25519") return null
            val enc = stanza.args.singleOrNull()?.let(Age::b64arg)?.takeIf { it.size == XWing.CT } ?: throw SealException.Provider("invalid age header")
            if (stanza.body.size != 32) throw SealException.Provider("invalid age header")
            val ss = xwing.decapsulate(enc) ?: throw SealException.Provider("invalid age header")
            return Hpke.open(ss, enc, xwing.pk, Age.PQ_INFO, stanza.body)
        }
    }

    internal class X25519Key(private val sk: ByteArray) : Key {
        private val pk = ByteArray(32).also { X25519.scalarMultBase(sk, 0, it, 0) }
        override fun recipient() = AgeRecipient.ofX25519(pk)
        override fun unwrap(stanza: Age.HeaderStanza): ByteArray? {
            if (stanza.tag != "X25519") return null
            val epk = stanza.args.singleOrNull()?.let(Age::b64arg)?.takeIf { it.size == 32 } ?: throw SealException.Provider("invalid age header")
            if (stanza.body.size != 32) throw SealException.Provider("invalid age header")
            val ss = ByteArray(32)
            if (!X25519.calculateAgreement(sk, 0, epk, 0, ss, 0)) throw SealException.Provider("invalid age header")
            val wrap = Crypto.hkdf(ss, epk + pk, Age.X25519_INFO.toByteArray())
            return Crypto.chachaOpen(wrap, ByteArray(12), stanza.body)
        }
    }

    /** The recipients of these identities, to seal a new document for them. */
    fun recipients(): List<AgeRecipient> = keys.map { it.recipient() }

    override fun unwrap(stanza: Stanza): DataKey? {
        if (stanza.kind != AgeRecipient.KIND) return null
        // age keeps its parameters inside the age file; others are not age's.
        if (stanza.params.isNotEmpty()) throw SealException.Format("@seal ${stanza.mechanism()}: age takes no parameters")
        val plain = Age.decrypt(stanza.body, keys) ?: return null
        return DataKey.of(plain)
    }

    override fun toString() = "AgeIdentity(${keys.size})"

    companion object {
        /**
         * The identities in the text of an age identity file: `AGE-SECRET-KEY-PQ-1…` and `AGE-SECRET-KEY-1…` lines,
         * with `#` comments and blank lines ignored. Throws [SealException.Provider], never showing the line.
         */
        @JvmStatic
        fun parse(text: String): AgeIdentity {
            val keys = text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.map { l ->
                fun bad(why: String) = SealException.Provider("not an age identity: $why")
                val (hrp, data) = Bech32.decode(l) ?: throw bad("invalid Bech32 encoding")
                if (l != l.uppercase()) throw bad("invalid Bech32 encoding")
                when (hrp) {
                    "age-secret-key-pq-" -> if (data.size == 32) PqKey(data) else throw bad("incorrect identity length")
                    "age-secret-key-" -> if (data.size == 32) X25519Key(data) else throw bad("incorrect identity length")
                    else -> throw bad("incorrect HRP")
                }
            }
            if (keys.isEmpty()) throw SealException.Provider("no age identity found")
            return AgeIdentity(keys)
        }

        /**
         * A new random post-quantum identity, as the text of an age identity file (a comment with its recipient, then
         * the `AGE-SECRET-KEY-PQ-1…` line), and its recipient.
         */
        @JvmStatic
        fun generate(): Pair<String, AgeRecipient> {
            val seed = Crypto.random(32)
            val public = PqKey(seed).recipient()
            return "# public key: $public\n${Bech32.encode("age-secret-key-pq-", seed).uppercase()}\n" to public
        }
    }
}

/** The age v1 file format (c2sp.org/age), for one small payload: the 32-byte data key. */
internal object Age {
    const val PQ_INFO = "age-encryption.org/mlkem768x25519"
    const val X25519_INFO = "age-encryption.org/v1/X25519"
    private const val INTRO = "age-encryption.org/v1"
    private const val CHUNK = 64 * 1024

    class HeaderStanza(val tag: String, val args: List<String>, val body: ByteArray)

    /** Canonical unpadded base64 of a stanza argument, or null. */
    fun b64arg(s: String): ByteArray? = try {
        Base64.getDecoder().decode(s).takeIf { Base64.getEncoder().withoutPadding().encodeToString(it) == s }
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun b64(b: ByteArray) = Base64.getEncoder().withoutPadding().encodeToString(b)

    fun encrypt(r: AgeRecipient, plain: ByteArray): ByteArray {
        val fileKey = Crypto.random(16)
        val stanza = if (r.pq != null) {
            val (enc, ss) = XWing.encapsulate(r.pq)
            HeaderStanza("mlkem768x25519", listOf(b64(enc)), Hpke.seal(ss, enc, r.pq, PQ_INFO, fileKey))
        } else {
            val esk = Crypto.random(32)
            val epk = ByteArray(32).also { X25519.scalarMultBase(esk, 0, it, 0) }
            val ss = ByteArray(32)
            check(X25519.calculateAgreement(esk, 0, r.x25519!!, 0, ss, 0)) { "non-contributory X25519 recipient key" }
            HeaderStanza("X25519", listOf(b64(epk)), Crypto.chachaSeal(Crypto.hkdf(ss, epk + r.x25519, X25519_INFO.toByteArray()), ByteArray(12), fileKey))
        }
        val header = StringBuilder("$INTRO\n-> ${stanza.tag} ${stanza.args.joinToString(" ")}\n")
        b64(stanza.body).chunked(64).let { if (it.isEmpty() || it.last().length == 64) it + "" else it }.forEach { header.append(it).append('\n') }
        header.append("---")
        val mac = Crypto.hmac(Crypto.hkdf(fileKey, ByteArray(0), "header".toByteArray()), header.toString().toByteArray())
        header.append(' ').append(b64(mac)).append('\n')
        val nonce = Crypto.random(16)
        val payloadKey = Crypto.hkdf(fileKey, nonce, "payload".toByteArray())
        return header.toString().toByteArray() + nonce + Crypto.chachaSeal(payloadKey, streamNonce(0, true), plain)
    }

    /** The payload of the age file [data] for one of [keys], or null if none of them matches a stanza. */
    fun decrypt(data: ByteArray, keys: List<AgeIdentity.Key>): ByteArray? {
        fun bad(): Nothing = throw SealException.Provider("invalid age header")
        var at = 0
        fun line(): String {
            val nl = (at until data.size).firstOrNull { data[it] == '\n'.code.toByte() } ?: bad()
            return String(data, at, nl - at, Charsets.US_ASCII).also { at = nl + 1 }
        }
        if (line() != INTRO) throw SealException.Provider("not an age v1 file")
        val stanzas = ArrayList<HeaderStanza>()
        var l = line()
        while (l.startsWith("-> ")) {
            val parts = l.substring(3).split(' ')
            if (parts.isEmpty() || parts.any { it.isEmpty() }) bad()
            val body = StringBuilder()
            while (true) {
                val b = line()
                if (b.length > 64) bad()
                body.append(b)
                if (b.length < 64) break
            }
            stanzas.add(HeaderStanza(parts[0], parts.drop(1), b64arg(body.toString()) ?: bad()))
            l = line()
        }
        if (!l.startsWith("--- ")) bad()
        val macText = (String(data, 0, at - l.length - 1, Charsets.US_ASCII) + "---").toByteArray()
        val mac = b64arg(l.substring(4))?.takeIf { it.size == 32 } ?: bad()
        var fileKey: ByteArray? = null
        for (s in stanzas) {
            for (k in keys) {
                fileKey = k.unwrap(s) ?: continue
                break
            }
            if (fileKey != null) break
        }
        if (fileKey == null) return null
        if (!MessageDigest.isEqual(Crypto.hmac(Crypto.hkdf(fileKey, ByteArray(0), "header".toByteArray()), macText), mac)) bad()
        if (data.size - at < 16) bad()
        val nonce = data.copyOfRange(at, at + 16)
        val payload = data.copyOfRange(at + 16, data.size)
        if (payload.size > CHUNK + Crypto.TAG) throw SealException.Provider("age payload is larger than a data key")
        return Crypto.chachaOpen(Crypto.hkdf(fileKey, nonce, "payload".toByteArray()), streamNonce(0, true), payload)
            ?: throw SealException.Provider("age payload does not decrypt")
    }

    /** STREAM nonce: 11-byte big-endian counter, then 1 for the last chunk. */
    private fun streamNonce(counter: Long, last: Boolean) = ByteArray(12).also {
        for (i in 0 until 8) it[10 - i] = (counter ushr (8 * i)).toByte()
        it[11] = if (last) 1 else 0
    }
}

/** HPKE (RFC 9180) base mode, single shot, with HKDF-SHA256 and ChaCha20-Poly1305, for the X-Wing KEM (0x647a). */
internal object Hpke {
    private val suite = "HPKE".toByteArray() + byteArrayOf(0x64, 0x7a, 0x00, 0x01, 0x00, 0x03)

    private fun extract(salt: ByteArray, label: String, ikm: ByteArray) =
        Crypto.hmac(salt, "HPKE-v1".toByteArray(), suite, label.toByteArray(), ikm)

    private fun expand(prk: ByteArray, label: String, info: ByteArray, len: Int) =
        Crypto.hkdfExpand(prk, byteArrayOf((len shr 8).toByte(), len.toByte()) + "HPKE-v1".toByteArray() + suite + label.toByteArray() + info, len)

    /** Key and base nonce of the key schedule for shared secret [ss] and [info]. */
    private fun schedule(ss: ByteArray, info: String): Pair<ByteArray, ByteArray> {
        val ctx = byteArrayOf(0) + extract(ByteArray(0), "psk_id_hash", ByteArray(0)) + extract(ByteArray(0), "info_hash", info.toByteArray())
        val secret = extract(ss, "secret", ByteArray(0))
        return expand(secret, "key", ctx, 32) to expand(secret, "base_nonce", ctx, 12)
    }

    @Suppress("UNUSED_PARAMETER")
    fun seal(ss: ByteArray, enc: ByteArray, pk: ByteArray, info: String, plain: ByteArray): ByteArray {
        val (key, nonce) = schedule(ss, info)
        return Crypto.chachaSeal(key, nonce, plain)
    }

    /** The plaintext, or null if it does not authenticate: another identity's stanza. */
    @Suppress("UNUSED_PARAMETER")
    fun open(ss: ByteArray, enc: ByteArray, pk: ByteArray, info: String, ct: ByteArray): ByteArray? {
        val (key, nonce) = schedule(ss, info)
        return Crypto.chachaOpen(key, nonce, ct)
    }
}

/** X-Wing (draft-connolly-cfrg-xwing-kem): ML-KEM-768 and X25519 combined with SHA3-256. */
internal object XWing {
    const val PK = 1184 + 32
    const val CT = 1088 + 32
    private val label = byteArrayOf(0x5c, 0x2e, 0x2f, 0x2f, 0x5e, 0x5c) // \.//^\
    private val random = SecureRandom()

    class Decapsulation(seed: ByteArray) {
        private val mlkem: MLKEMPrivateKeyParameters
        private val skX = ByteArray(32)
        val pk: ByteArray

        init {
            val shake = SHAKEDigest(256).apply { update(seed, 0, seed.size) }
            val expanded = ByteArray(96).also { shake.doFinal(it, 0, 96) }
            mlkem = MLKEMPrivateKeyParameters(MLKEMParameters.ml_kem_768, expanded.copyOf(64))
            expanded.copyInto(skX, 0, 64, 96)
            val pkX = ByteArray(32).also { X25519.scalarMultBase(skX, 0, it, 0) }
            pk = mlkem.publicKey + pkX
        }

        /** The shared secret of [ct], or null for a non-contributory X25519 part. */
        fun decapsulate(ct: ByteArray): ByteArray? {
            val ssM = MLKEMExtractor(mlkem).extractSecret(ct.copyOf(1088))
            val ctX = ct.copyOfRange(1088, CT)
            val ssX = ByteArray(32)
            if (!X25519.calculateAgreement(skX, 0, ctX, 0, ssX, 0)) return null
            return combine(ssM, ssX, ctX, pk.copyOfRange(1184, PK))
        }
    }

    /** A fresh encapsulation to [pk]: the ciphertext and the shared secret. */
    fun encapsulate(pk: ByteArray): Pair<ByteArray, ByteArray> {
        val m = MLKEMGenerator(random).generateEncapsulated(MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, pk.copyOf(1184)))
        val ekX = Crypto.random(32)
        val ctX = ByteArray(32).also { X25519.scalarMultBase(ekX, 0, it, 0) }
        val pkX = pk.copyOfRange(1184, PK)
        val ssX = ByteArray(32)
        check(X25519.calculateAgreement(ekX, 0, pkX, 0, ssX, 0)) { "non-contributory X25519 recipient key" }
        return (m.encapsulation + ctX) to combine(m.secret, ssX, ctX, pkX)
    }

    private fun combine(ssM: ByteArray, ssX: ByteArray, ctX: ByteArray, pkX: ByteArray): ByteArray {
        val d = SHA3Digest(256)
        for (b in listOf(ssM, ssX, ctX, pkX, label)) d.update(b, 0, b.size)
        return ByteArray(32).also { d.doFinal(it, 0) }
    }
}

/** Bech32 (BIP 173, not bech32m), without its 90-character limit: age keys are longer. */
internal object Bech32 {
    private const val CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
    private val GEN = intArrayOf(0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3)

    private fun polymod(values: IntArray): Int {
        var chk = 1
        for (v in values) {
            val b = chk ushr 25
            chk = ((chk and 0x1ffffff) shl 5) xor v
            for (i in 0 until 5) if ((b ushr i) and 1 == 1) chk = chk xor GEN[i]
        }
        return chk
    }

    private fun expandHrp(hrp: String) = IntArray(hrp.length * 2 + 1).also { out ->
        hrp.forEachIndexed { i, c ->
            out[i] = c.code ushr 5
            out[i + hrp.length + 1] = c.code and 31
        }
    }

    fun encode(hrp: String, data: ByteArray): String {
        val h = hrp.lowercase()
        val five = convert(data.map { it.toInt() and 0xFF }, 8, 5, true)!!
        val mod = polymod(expandHrp(h) + five.toIntArray() + IntArray(6)) xor 1
        val checksum = (0 until 6).map { (mod ushr (5 * (5 - it))) and 31 }
        return h + "1" + (five + checksum).joinToString("") { CHARSET[it].toString() }
    }

    /** The lowercase HRP and the data of [s], or null if it is not valid Bech32. */
    fun decode(s: String): Pair<String, ByteArray>? {
        if (s != s.lowercase() && s != s.uppercase()) return null
        val l = s.lowercase()
        val sep = l.lastIndexOf('1')
        if (sep < 1 || sep + 7 > l.length || l.any { it.code < 33 || it.code > 126 }) return null
        val hrp = l.substring(0, sep)
        val values = l.substring(sep + 1).map { CHARSET.indexOf(it).takeIf { i -> i >= 0 } ?: return null }
        if (polymod(expandHrp(hrp) + values.toIntArray()) != 1) return null
        val bytes = convert(values.dropLast(6), 5, 8, false) ?: return null
        return hrp to ByteArray(bytes.size) { bytes[it].toByte() }
    }

    private fun convert(data: List<Int>, from: Int, to: Int, pad: Boolean): List<Int>? {
        var acc = 0
        var bits = 0
        val out = ArrayList<Int>()
        val max = (1 shl to) - 1
        for (v in data) {
            acc = (acc shl from) or v
            bits += from
            while (bits >= to) {
                bits -= to
                out.add((acc ushr bits) and max)
            }
        }
        if (pad) {
            if (bits > 0) out.add((acc shl (to - bits)) and max)
        } else if (bits >= from || ((acc shl (to - bits)) and max) != 0) {
            return null
        }
        return out
    }
}
