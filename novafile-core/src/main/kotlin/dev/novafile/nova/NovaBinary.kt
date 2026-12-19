package dev.novafile.nova

import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.math.BigInteger
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.time.Instant
import java.util.Arrays
import java.util.zip.CRC32

/**
 * A frame (§5.4). [meta] frames (flag `0x20`, proposal 0002) carry stream-control values such as `!header` and
 * `!end` rather than data. [seal] holds the arguments of the document's `@seal` lines (flag `0x40`, proposal 0012),
 * which hold the data key of its sealed values.
 */
data class NovaFrame @JvmOverloads constructor(val value: Value, val schema: String? = null, val flags: Int = 0, val seal: List<String> = emptyList()) {
    val meta: Boolean get() = flags and NovaBinary.FLAG_META != 0
}

/** One step of [NovaBinary.readFrames]: a frame, or a frame that failed, at its byte offset. */
data class FrameResult(val offset: Int, val frame: NovaFrame?, val error: NovaException?)

object NovaBinary {
    private const val NULL = 0x00
    private const val FALSE = 0x01
    private const val TRUE = 0x02
    private const val INT = 0x03
    private const val FLOAT = 0x04
    private const val DECIMAL = 0x05
    private const val STRING = 0x06
    private const val BYTES = 0x07
    private const val TIMESTAMP = 0x08
    private const val DURATION = 0x09
    private const val LIST = 0x0A
    private const val TUPLE = 0x0B
    private const val SET = 0x0C
    private const val RECORD = 0x0D
    private const val MAP = 0x0E
    private const val UNIT_VARIANT = 0x0F
    private const val VARIANT = 0x10
    private const val RATIONAL = 0x11
    private const val RECORD_LIST = 0x13

    /** Frame flag: a schema reference follows the flags. */
    const val FLAG_SCHEMA = 0x01
    /** Frame flag: the payload is in canonical form. */
    const val FLAG_CANONICAL = 0x02
    /** Frame flag: a CRC-32 of the payload follows it. */
    const val FLAG_CRC32 = 0x04
    /** Frame flag: the payload may contain string back-references. */
    const val FLAG_DEDUPE = 0x08
    /** Frame flag: the payload may contain record lists. */
    const val FLAG_TABLES = 0x10
    /** Frame flag (proposal 0002): the payload is a stream-control value, not a data record. */
    const val FLAG_META = 0x20

    /** Frame flag: the document's `@seal` lines follow the schema reference (proposal 0012.4.5). */
    const val FLAG_SEAL = 0x40
    private const val KNOWN_FLAGS = 0x7F
    /** The largest frame payload read: 64 MiB. */
    const val MAX_PAYLOAD = 64 shl 20

    /** Nesting limit for decoding (the spec requires at least 64). */
    const val MAX_DEPTH = 128
    private const val MAX_STRINGS = 1 shl 20
    private val MAGIC = byteArrayOf(0x4E, 0x4F, 0x56, 0x41)
    private val UTF8_UNSIGNED = Comparator<ByteArray> { a, b -> Arrays.compareUnsigned(a, b) }

    /** The canonical encoding (§5.2): the basis of equality, ordering and revisions. */
    @JvmStatic
    fun canonical(value: Value): ByteArray = Encoder(canonical = true, dedupe = false, tables = false).run(value)

    /** A compact encoding with string back-references and record lists; not canonical. */
    @JvmStatic
    fun encode(value: Value): ByteArray = Encoder(canonical = false, dedupe = true, tables = true).run(value)

    /** The revision of [value]: `sha256:` and 64 lowercase hex digits. */
    @JvmStatic
    fun revision(value: Value): String =
        "sha256:" + MessageDigest.getInstance("SHA-256").digest(canonical(value)).joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }

    /** Decode exactly one value from [bytes], rejecting malformed and trailing input. */
    @JvmStatic
    fun decode(bytes: ByteArray): Value {
        val d = Decoder(bytes, 0, bytes.size)
        val v = d.value()
        if (d.pos != bytes.size) throw NovaException("trailing bytes after the value", offset = d.pos)
        return v
    }

    /**
     * Wrap [value] in a frame, canonical or compact, with an optional schema reference and CRC-32; [meta] marks a
     * stream-control frame, and [seal] holds the arguments of the document's `@seal` lines.
     */
    @JvmStatic
    @JvmOverloads
    fun writeFrame(value: Value, schema: String? = null, canonical: Boolean = false, crc32: Boolean = true, meta: Boolean = false, seal: List<String> = emptyList()): ByteArray {
        val payload = if (canonical) canonical(value) else encode(value)
        var flags = if (canonical) FLAG_CANONICAL else FLAG_DEDUPE or FLAG_TABLES
        if (schema != null) flags = flags or FLAG_SCHEMA
        if (crc32) flags = flags or FLAG_CRC32
        if (meta) flags = flags or FLAG_META
        if (seal.isNotEmpty()) flags = flags or FLAG_SEAL
        val out = Buf()
        out.bytes(MAGIC)
        out.byte(0x01)
        out.byte(flags)
        if (schema != null) {
            val s = schema.toByteArray(Charsets.UTF_8)
            out.varint(s.size.toLong())
            out.bytes(s)
        }
        if (seal.isNotEmpty()) {
            out.varint(seal.size.toLong())
            for (line in seal) {
                val l = line.toByteArray(Charsets.UTF_8)
                out.varint(l.size.toLong())
                out.bytes(l)
            }
        }
        out.varint(payload.size.toLong())
        out.bytes(payload)
        if (crc32) {
            val c = CRC32().apply { update(payload) }.value
            out.bytes(byteArrayOf((c ushr 24).toByte(), (c ushr 16).toByte(), (c ushr 8).toByte(), c.toByte()))
        }
        return out.toByteArray()
    }

    /** Read exactly one frame from [bytes]. */
    @JvmStatic
    fun readFrame(bytes: ByteArray): NovaFrame {
        val (frame, end) = decodeFrame(bytes, 0)
        if (end != bytes.size) throw NovaException("trailing bytes after the frame", offset = end)
        return frame
    }

    /**
     * Read the frames of a binary stream (§5.5). With [recover], a malformed frame is reported and reading
     * resumes at the next `NOVA` magic after its start; otherwise reading stops after the first error.
     */
    @JvmStatic
    @JvmOverloads
    fun readFrames(bytes: ByteArray, recover: Boolean = true): Sequence<FrameResult> = sequence {
        var at = 0
        // After the first error, checksums come from prefix CRCs, so resyncing stays linear in the input.
        var ranges: Crc32Ranges? = null
        while (at < bytes.size) {
            try {
                val (frame, end) = decodeFrame(bytes, at, ranges)
                yield(FrameResult(at, frame, null))
                at = end
            } catch (e: NovaException) {
                yield(FrameResult(at, null, e))
                if (!recover) return@sequence
                if (ranges == null) ranges = Crc32Ranges(bytes)
                var next = at + 1
                while (next <= bytes.size - 4 && !(bytes[next] == MAGIC[0] && bytes[next + 1] == MAGIC[1] && bytes[next + 2] == MAGIC[2] && bytes[next + 3] == MAGIC[3])) next++
                at = if (next <= bytes.size - 4) next else bytes.size
            }
        }
    }

    /** Decode the frame starting at [at]; returns it and the offset just past it. */
    private fun decodeFrame(bytes: ByteArray, at: Int, ranges: Crc32Ranges? = null): Pair<NovaFrame, Int> {
        val n = bytes.size - at
        if (n < 6) throw NovaException(if (n >= 4 && !matchesMagic(bytes, at)) "bad magic" else "truncated frame", offset = at)
        if (!matchesMagic(bytes, at)) throw NovaException("not a NOVA frame (bad magic)", offset = at)
        val d = Decoder(bytes, at + 4, bytes.size)
        val version = d.byte()
        if (version != 1) throw NovaException("unsupported frame version $version", offset = at + 4)
        val flags = d.byte()
        if (flags and KNOWN_FLAGS.inv() != 0) throw NovaException("unknown frame flags 0x%02X".format(java.util.Locale.ROOT, flags), offset = at + 5)
        val schema = if (flags and FLAG_SCHEMA != 0) d.literal(d.count()) else null
        val seal = if (flags and FLAG_SEAL != 0) List(d.count()) { d.literal(d.count()) } else emptyList()
        val len = d.count()
        if (len > MAX_PAYLOAD) throw NovaException("payload length $len exceeds $MAX_PAYLOAD", offset = d.pos)
        val start = d.pos
        var end = start + len
        if (flags and FLAG_CRC32 != 0) {
            if (end + 4 > bytes.size) throw NovaException("truncated frame", offset = end)
            val stored = (0 until 4).fold(0L) { acc, i -> (acc shl 8) or (bytes[end + i].toLong() and 0xFF) }
            val actual = ranges?.range(start, end) ?: CRC32().apply { update(bytes, start, len) }.value
            if (stored != actual) throw NovaException("CRC mismatch: expected %08x, got %08x".format(java.util.Locale.ROOT, stored, actual), offset = at)
        }
        val payload = Decoder(bytes, start, start + len)
        val value = payload.value()
        if (payload.pos != start + len) throw NovaException("payload length does not match value", offset = payload.pos)
        if (flags and FLAG_CRC32 != 0) end += 4
        return NovaFrame(value, schema, flags, seal) to end
    }

    private fun matchesMagic(b: ByteArray, at: Int) = (0 until 4).all { b[at + it] == MAGIC[it] }

    // ------------------------------------------------------------------
    // Encoding
    // ------------------------------------------------------------------

    private class Buf : ByteArrayOutputStream() {
        fun byte(b: Int) = write(b)
        fun bytes(b: ByteArray) = write(b, 0, b.size)

        /** Unsigned LEB128 of a non-negative long. */
        fun varint(v: Long) {
            var x = v
            while (x and 0x7FL.inv() != 0L) {
                write(((x and 0x7F) or 0x80).toInt())
                x = x ushr 7
            }
            write(x.toInt())
        }

        fun varint(v: BigInteger) {
            if (v.bitLength() < 63) return varint(v.toLong())
            var x = v
            val mask = BigInteger.valueOf(0x7F)
            while (x.bitLength() > 7) {
                write(x.and(mask).toInt() or 0x80)
                x = x.shiftRight(7)
            }
            write(x.toInt())
        }

        fun zigzag(v: BigInteger) = varint(if (v.signum() >= 0) v.shiftLeft(1) else v.negate().shiftLeft(1) - BigInteger.ONE)
    }

    private fun varintLen(v: Long): Int {
        var n = 1
        var x = v
        while (x >= 0x80) {
            x = x ushr 7
            n++
        }
        return n
    }

    private class Encoder(val canonical: Boolean, val dedupe: Boolean, val tables: Boolean) {
        private val table = HashMap<String, Int>()
        private var next = 0

        fun run(v: Value): ByteArray = Buf().also { value(it, v) }.toByteArray()

        private fun string(out: Buf, s: String) {
            val b = s.toByteArray(Charsets.UTF_8)
            if (dedupe) {
                val idx = table[s]
                if (idx != null) {
                    val ref = (idx.toLong() shl 1) or 1
                    if (varintLen(ref) < varintLen(b.size.toLong() shl 1) + b.size) {
                        out.varint(ref)
                        return
                    }
                }
                table[s] = next
            }
            out.varint(b.size.toLong() shl 1)
            out.bytes(b)
            next++
        }

        private fun sorted(items: List<Value>) = items.map(::canonical).sortedWith(UTF8_UNSIGNED)

        private fun value(out: Buf, v: Value) {
            when (v) {
                NullValue -> out.byte(NULL)
                is BoolValue -> out.byte(if (v.value) TRUE else FALSE)
                is IntValue -> {
                    out.byte(INT)
                    out.zigzag(v.value)
                }
                is FloatValue -> {
                    out.byte(FLOAT)
                    val bits = if (v.value.isNaN()) 0x7FF8000000000000L else v.value.toRawBits()
                    for (i in 7 downTo 0) out.byte((bits ushr (8 * i)).toInt() and 0xFF)
                }
                is DecimalValue -> {
                    out.byte(DECIMAL)
                    out.zigzag(v.coefficient)
                    out.zigzag(BigInteger.valueOf(v.exponent.toLong()))
                }
                is RationalValue -> {
                    out.byte(RATIONAL)
                    out.zigzag(v.value.numerator)
                    out.varint(v.value.denominator)
                }
                is StringValue -> {
                    out.byte(STRING)
                    string(out, v.value)
                }
                is BytesValue -> {
                    out.byte(BYTES)
                    out.varint(v.value.size.toLong())
                    out.bytes(v.value)
                }
                is TimestampValue -> {
                    out.byte(TIMESTAMP)
                    out.zigzag(BigInteger.valueOf(v.value.epochSecond))
                    out.varint(v.value.nano.toLong())
                }
                is DurationValue -> {
                    out.byte(DURATION)
                    out.zigzag(Scalars.durationNanos(v.value))
                }
                is ListValue -> {
                    val fields = if (tables && !canonical) tableShape(v.items) else null
                    if (fields != null) recordList(out, v.items, fields) else seq(out, LIST, v.items)
                }
                is TupleValue -> seq(out, TUPLE, v.items)
                is SetValue -> if (canonical) {
                    out.byte(SET)
                    out.varint(v.items.size.toLong())
                    sorted(v.items).forEach(out::bytes)
                } else {
                    seq(out, SET, v.items)
                }
                is RecordValue -> {
                    out.byte(RECORD)
                    out.varint(v.fields.size.toLong())
                    val entries = if (canonical) {
                        v.fields.entries.sortedWith(compareBy(UTF8_UNSIGNED) { it.key.toByteArray(Charsets.UTF_8) })
                    } else {
                        v.fields.entries
                    }
                    for ((k, x) in entries) {
                        string(out, k)
                        value(out, x)
                    }
                }
                is MapValue -> {
                    out.byte(MAP)
                    out.varint(v.entries.size.toLong())
                    if (canonical) {
                        v.entries.map { (k, x) -> canonical(k) to canonical(x) }
                            .sortedWith { a, b -> Arrays.compareUnsigned(a.first, b.first) }
                            .forEach { (k, x) ->
                                out.bytes(k)
                                out.bytes(x)
                            }
                    } else {
                        for ((k, x) in v.entries) {
                            value(out, k)
                            value(out, x)
                        }
                    }
                }
                is VariantValue -> {
                    out.byte(if (v.payload == null) UNIT_VARIANT else VARIANT)
                    string(out, v.tag)
                    v.payload?.let { value(out, it) }
                }
            }
        }

        private fun seq(out: Buf, tag: Int, items: List<Value>) {
            out.byte(tag)
            out.varint(items.size.toLong())
            items.forEach { value(out, it) }
        }

        private fun recordList(out: Buf, items: List<Value>, fields: List<String>) {
            out.byte(RECORD_LIST)
            out.varint(items.size.toLong())
            out.varint(fields.size.toLong())
            fields.forEach { string(out, it) }
            val dense = items.all { (it as RecordValue).fields.size == fields.size }
            out.byte(if (dense) 0 else 1)
            for (row in items) {
                val r = (row as RecordValue).fields
                if (!dense) {
                    val bits = ByteArray((fields.size + 7) / 8)
                    fields.forEachIndexed { i, f -> if (f in r) bits[i / 8] = (bits[i / 8].toInt() or (1 shl (i % 8))).toByte() }
                    out.bytes(bits)
                }
                for (f in fields) r[f]?.let { value(out, it) }
            }
        }

        /** Field order for a record list: ≥ 2 non-empty records in a shared key order, at least half dense. */
        private fun tableShape(items: List<Value>): List<String>? {
            if (items.size < 2) return null
            val fields = ArrayList<String>()
            var present = 0L
            for (v in items) {
                if (v !is RecordValue || v.fields.isEmpty()) return null
                var last = -1
                for (k in v.fields.keys) {
                    var idx = fields.indexOf(k)
                    if (idx < 0) {
                        fields.add(k)
                        idx = fields.size - 1
                    }
                    if (idx < last) return null
                    last = idx
                    present++
                }
            }
            return if (fields.size <= 256 && present * 2 >= fields.size.toLong() * items.size) fields else null
        }
    }

    // ------------------------------------------------------------------
    // Decoding
    // ------------------------------------------------------------------

    private class Decoder(val buf: ByteArray, start: Int, val end: Int) {
        var pos = start
        private var depth = 0
        private val strings = ArrayList<String>()

        fun fail(msg: String, at: Int = pos): Nothing = throw NovaException(msg, offset = at)

        fun byte(): Int {
            if (pos >= end) fail("unexpected end of input")
            return buf[pos++].toInt() and 0xFF
        }

        /** Unsigned LEB128 up to 128 bits; rejects overflow and non-minimal encodings. */
        fun varint(): BigInteger {
            var v = BigInteger.ZERO
            var shift = 0
            while (true) {
                val b = byte()
                if (shift == 0 && b and 0x80 == 0) return BigInteger.valueOf(b.toLong())
                if (shift == 126 && (b and 0x7F > 0x03 || b and 0x80 != 0)) fail("varint overflow")
                v = v.or(BigInteger.valueOf((b and 0x7F).toLong()).shiftLeft(shift))
                if (b and 0x80 == 0) {
                    if (b == 0 && shift > 0) fail("non-minimal varint")
                    return v
                }
                shift += 7
            }
        }

        /** An element count or length, checked against the remaining input before any allocation. */
        fun count(): Int {
            val n = varint()
            if (n > BigInteger.valueOf((end - pos).toLong())) fail("element count exceeds remaining input")
            return n.toInt()
        }

        fun literal(len: Int): String {
            val start = pos
            pos += len
            return try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(buf, start, len)).toString()
            } catch (_: CharacterCodingException) {
                fail("invalid UTF-8", start)
            }
        }

        private fun unzigzag(u: BigInteger): BigInteger = if (u.testBit(0)) u.shiftRight(1).not() else u.shiftRight(1)

        private fun string(): String {
            val h = varint()
            if (h.testBit(0)) {
                val idx = h.shiftRight(1)
                if (idx >= BigInteger.valueOf(strings.size.toLong())) fail("string back-reference $idx out of range")
                return strings[idx.toInt()]
            }
            val len = h.shiftRight(1)
            if (len > BigInteger.valueOf((end - pos).toLong())) fail("string length exceeds input")
            val s = literal(len.toInt())
            if (strings.size >= MAX_STRINGS) fail("string table limit exceeded")
            strings.add(s)
            return s
        }

        private inline fun <T> nested(levels: Int, f: () -> T): T {
            depth += levels
            if (depth > MAX_DEPTH) fail("nesting depth limit exceeded")
            try {
                return f()
            } finally {
                depth -= levels
            }
        }

        /** Rethrow a model constraint violation as a decode error at [at]. */
        private inline fun <T> checked(at: Int, f: () -> T): T = try {
            f()
        } catch (e: IllegalArgumentException) {
            fail(e.message ?: "invalid value", at)
        }

        fun value(): Value {
            val start = pos
            return when (val tag = byte()) {
                NULL -> NullValue
                FALSE -> BoolValue.FALSE
                TRUE -> BoolValue.TRUE
                INT -> checked(start) { IntValue(unzigzag(varint())) }
                FLOAT -> {
                    if (end - pos < 8) fail("length exceeds input")
                    var bits = 0L
                    repeat(8) { bits = (bits shl 8) or byte().toLong() }
                    FloatValue(Double.fromBits(bits))
                }
                DECIMAL -> {
                    val c = unzigzag(varint())
                    val e = unzigzag(varint())
                    if (e.bitLength() > 31) fail("decimal exponent out of range")
                    if (c.bitLength() > 127) fail("decimal coefficient out of range")
                    if ((c.signum() == 0 && e.signum() != 0) || (c.signum() != 0 && c.mod(BigInteger.TEN).signum() == 0)) {
                        fail("decimal is not normalized", start)
                    }
                    DecimalValue(c, e.toInt())
                }
                RATIONAL -> {
                    val n = unzigzag(varint())
                    val d = varint()
                    if (d.signum() == 0 || d.bitLength() > 127) fail("invalid rational denominator", start)
                    val r = checked(start) { Rational(n, d) }
                    if (r.numerator != n || r.denominator != d) fail("rational is not normalized", start)
                    RationalValue(r)
                }
                STRING -> StringValue(string())
                BYTES -> {
                    val n = count()
                    pos += n
                    BytesValue(buf.copyOfRange(pos - n, pos))
                }
                TIMESTAMP -> {
                    val secs = unzigzag(varint())
                    val nanos = varint()
                    if (secs.bitLength() > 63 || nanos >= BigInteger.valueOf(1_000_000_000)) fail("timestamp out of range", start)
                    checked(start) { TimestampValue(Instant.ofEpochSecond(secs.toLong(), nanos.toLong())) }
                }
                DURATION -> DurationValue(Scalars.durationOfNanos(unzigzag(varint())) ?: fail("duration out of range", start))
                LIST, TUPLE, SET -> {
                    val n = count()
                    val items = nested(1) { List(n) { value() } }
                    when (tag) {
                        LIST -> ListValue(items)
                        TUPLE -> TupleValue(items)
                        else -> checked(start) { SetValue(items) }
                    }
                }
                RECORD -> {
                    val n = count()
                    val fields = LinkedHashMap<String, Value>()
                    nested(1) {
                        repeat(n) {
                            val k = string()
                            if (fields.put(k, value()) != null) fail("duplicate record key \"$k\"", start)
                        }
                    }
                    RecordValue(fields)
                }
                MAP -> {
                    val n = count()
                    val entries = nested(1) { List(n) { value() to value() } }
                    checked(start) { MapValue(entries) }
                }
                RECORD_LIST -> {
                    val n = count()
                    val k = count()
                    val fields = List(k) { string() }
                    if (fields.toSet().size != k) fail("duplicate record-list field", start)
                    val dense = when (val m = byte()) {
                        0 -> true
                        1 -> false
                        else -> fail("invalid record-list mode $m")
                    }
                    val rows = nested(2) {
                        List(n) {
                            val present = if (dense) {
                                BooleanArray(k) { true }
                            } else {
                                val nb = (k + 7) / 8
                                if (end - pos < nb) fail("length exceeds input")
                                val bits = buf.copyOfRange(pos, pos + nb)
                                pos += nb
                                if (k % 8 != 0 && (bits[k / 8].toInt() and 0xFF) ushr (k % 8) != 0) fail("unused record-list presence bits must be zero")
                                BooleanArray(k) { i -> bits[i / 8].toInt() and (1 shl (i % 8)) != 0 }
                            }
                            val r = LinkedHashMap<String, Value>()
                            fields.forEachIndexed { i, f -> if (present[i]) r[f] = value() }
                            RecordValue(r)
                        }
                    }
                    ListValue(rows)
                }
                UNIT_VARIANT -> checked(start) { VariantValue(string()) }
                VARIANT -> {
                    val name = string()
                    val payload = nested(1) { value() }
                    checked(start) { VariantValue(name, payload) }
                }
                else -> fail("unknown type tag 0x%02X".format(java.util.Locale.ROOT, tag), start)
            }
        }
    }
}
