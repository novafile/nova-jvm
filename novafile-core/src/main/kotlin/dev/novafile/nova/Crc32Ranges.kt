package dev.novafile.nova

import java.util.zip.CRC32

/**
 * CRC-32 (IEEE) of any byte range of a buffer in constant time after one linear pass, as the reference does for
 * frame recovery: prefix CRCs every [STEP] bytes, combined with zlib's `crc32_combine` arithmetic. Without it,
 * resyncing over many bogus frame headers would checksum the same bytes again for every candidate.
 */
internal class Crc32Ranges(private val buf: ByteArray) {
    private val marks: IntArray = run {
        val n = buf.size / STEP
        val m = IntArray(n + 1)
        val shift = x2nmodp(STEP.toLong())
        for (k in 0 until n) m[k + 1] = multmodp(shift, m[k]) xor crc(k * STEP, STEP)
        m
    }

    /** The CRC-32 of `buf[from, to)`. */
    fun range(from: Int, to: Int): Long = (prefix(to) xor multmodp(x2nmodp((to - from).toLong()), prefix(from))).toLong() and 0xFFFFFFFFL

    private fun prefix(i: Int): Int {
        val k = i / STEP
        val rest = i - k * STEP
        return if (rest == 0) marks[k] else multmodp(x2nmodp(rest.toLong()), marks[k]) xor crc(k * STEP, rest)
    }

    private fun crc(off: Int, len: Int): Int = CRC32().apply { update(buf, off, len) }.value.toInt()

    private companion object {
        const val STEP = 64
        const val POLY = 0xEDB88320.toInt()

        /** `a * b mod p` over GF(2), reflected, as in zlib. */
        fun multmodp(a: Int, b0: Int): Int {
            var m = 1 shl 31
            var p = 0
            var b = b0
            while (true) {
                if (a and m != 0) {
                    p = p xor b
                    if (a and (m - 1) == 0) break
                }
                m = m ushr 1
                b = if (b and 1 != 0) (b ushr 1) xor POLY else b ushr 1
            }
            return p
        }

        /** x^(2^k) mod p for k = 0..31. */
        val X2N: IntArray = IntArray(32).also { t ->
            var p = 1 shl 30 // x^1
            t[0] = p
            for (n in 1 until 32) {
                p = multmodp(p, p)
                t[n] = p
            }
        }

        /** x^(8 * bytes) mod p: the operator that shifts a CRC past [bytes] zero bytes. */
        fun x2nmodp(bytes: Long): Int {
            var n = bytes
            var k = 3
            var p = 1 shl 31 // x^0
            while (n != 0L) {
                if (n and 1L != 0L) p = multmodp(X2N[k and 31], p)
                n = n ushr 1
                k++
            }
            return p
        }
    }
}
