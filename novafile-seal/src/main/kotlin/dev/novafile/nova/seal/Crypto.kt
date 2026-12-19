package dev.novafile.nova.seal

import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.security.SecureRandom

/** The primitives of sealing and of age, on Bouncy Castle's lightweight API (no provider to register). */
internal object Crypto {
    private val random = SecureRandom()

    /** [n] random bytes. */
    fun random(n: Int) = ByteArray(n).also(random::nextBytes)

    /** ChaCha20-Poly1305 (RFC 8439) with a 12-byte nonce: the ciphertext with its 16-byte tag. */
    fun chachaSeal(key: ByteArray, nonce: ByteArray, plain: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray =
        chacha(true, key, nonce, plain, aad)!!

    /** The plaintext of [ct] (ciphertext and tag), or null if it does not authenticate. */
    fun chachaOpen(key: ByteArray, nonce: ByteArray, ct: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray? =
        if (ct.size < TAG) null else chacha(false, key, nonce, ct, aad)

    private fun chacha(encrypt: Boolean, key: ByteArray, nonce: ByteArray, input: ByteArray, aad: ByteArray): ByteArray? {
        val c = ChaCha20Poly1305()
        c.init(encrypt, AEADParameters(KeyParameter(key), TAG * 8, nonce, aad))
        val out = ByteArray(c.getOutputSize(input.size))
        return try {
            val n = c.processBytes(input, 0, input.size, out, 0)
            c.doFinal(out, n)
            out
        } catch (_: InvalidCipherTextException) {
            null
        }
    }

    /** XChaCha20-Poly1305 with a 24-byte nonce: ChaCha20-Poly1305 under the HChaCha20 subkey of its first 16 bytes. */
    fun xchachaSeal(key: ByteArray, nonce: ByteArray, plain: ByteArray, aad: ByteArray): ByteArray =
        chachaSeal(hchacha20(key, nonce.copyOfRange(0, 16)), xnonce(nonce), plain, aad)

    /** The plaintext of an XChaCha20-Poly1305 [ct], or null if it does not authenticate. */
    fun xchachaOpen(key: ByteArray, nonce: ByteArray, ct: ByteArray, aad: ByteArray): ByteArray? =
        chachaOpen(hchacha20(key, nonce.copyOfRange(0, 16)), xnonce(nonce), ct, aad)

    /** The 12-byte ChaCha20 nonce of an XChaCha20 nonce: four zero bytes and its last 8. */
    private fun xnonce(nonce: ByteArray) = ByteArray(4) + nonce.copyOfRange(16, 24)

    /** HChaCha20 (draft-irtf-cfrg-xchacha §2.2): 20 ChaCha rounds without the final addition, words 0–3 and 12–15. */
    fun hchacha20(key: ByteArray, nonce16: ByteArray): ByteArray {
        val x = IntArray(16)
        x[0] = 0x61707865
        x[1] = 0x3320646e
        x[2] = 0x79622d32
        x[3] = 0x6b206574
        for (i in 0 until 8) x[4 + i] = le32(key, 4 * i)
        for (i in 0 until 4) x[12 + i] = le32(nonce16, 4 * i)
        repeat(10) {
            quarter(x, 0, 4, 8, 12)
            quarter(x, 1, 5, 9, 13)
            quarter(x, 2, 6, 10, 14)
            quarter(x, 3, 7, 11, 15)
            quarter(x, 0, 5, 10, 15)
            quarter(x, 1, 6, 11, 12)
            quarter(x, 2, 7, 8, 13)
            quarter(x, 3, 4, 9, 14)
        }
        val out = ByteArray(32)
        intArrayOf(0, 1, 2, 3, 12, 13, 14, 15).forEachIndexed { i, w ->
            for (b in 0 until 4) out[4 * i + b] = (x[w] ushr (8 * b)).toByte()
        }
        return out
    }

    private fun quarter(x: IntArray, a: Int, b: Int, c: Int, d: Int) {
        x[a] += x[b]
        x[d] = Integer.rotateLeft(x[d] xor x[a], 16)
        x[c] += x[d]
        x[b] = Integer.rotateLeft(x[b] xor x[c], 12)
        x[a] += x[b]
        x[d] = Integer.rotateLeft(x[d] xor x[a], 8)
        x[c] += x[d]
        x[b] = Integer.rotateLeft(x[b] xor x[c], 7)
    }

    private fun le32(b: ByteArray, at: Int) =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

    /** HKDF-SHA256 (RFC 5869) of [ikm] with [salt] and [info], [len] bytes. */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, len: Int = 32): ByteArray {
        val g = HKDFBytesGenerator(SHA256Digest())
        g.init(HKDFParameters(ikm, salt, info))
        return ByteArray(len).also { g.generateBytes(it, 0, len) }
    }

    /** HMAC-SHA256 of [data] under [key]; an empty key is allowed, as HKDF-Extract needs one. */
    fun hmac(key: ByteArray, vararg data: ByteArray): ByteArray {
        val m = HMac(SHA256Digest())
        m.init(KeyParameter(key))
        for (d in data) m.update(d, 0, d.size)
        return ByteArray(32).also { m.doFinal(it, 0) }
    }

    /** HKDF-Expand (RFC 5869) of [prk] with [info], [len] bytes. */
    fun hkdfExpand(prk: ByteArray, info: ByteArray, len: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var t = ByteArray(0)
        var i = 1
        while (out.size() < len) {
            t = hmac(prk, t, info, byteArrayOf(i++.toByte()))
            out.write(t)
        }
        return out.toByteArray().copyOf(len)
    }

    /** Length of a Poly1305 tag. */
    const val TAG = 16
}
