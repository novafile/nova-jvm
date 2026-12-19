package dev.novafile.nova

import java.math.BigDecimal
import java.math.BigInteger
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Base64

/** Scalar grammars and canonical spellings (spec §4.4–4.10). */
object Scalars {
    /** Characters that may not begin a plain scalar or flow word (§4.4). */
    internal const val RESERVED_START = "!\"#$%&'*,:<=>?@[\\]^`{|}~()"

    private val NS: BigInteger = BigInteger.valueOf(1_000_000_000)
    private val DURATION_UNITS = listOf('d' to 86_400L, 'h' to 3_600L, 'm' to 60L, 's' to 1L)
    private val ISO_DATE_UNITS = listOf('W' to 7 * 86_400L, 'D' to 86_400L)
    private val ISO_TIME_UNITS = listOf('H' to 3_600L, 'M' to 60L, 'S' to 1L)
    private val DECIMAL = Regex("-?[0-9]+(\\.[0-9]+)?([eE][+-]?[0-9]+)?")
    private val BASE64 = Regex("([A-Za-z0-9+/]{4})*([A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?")

    internal enum class NumKind { INT, FLOAT, RATIONAL }

    @JvmStatic
    fun isIdentStart(c: Char) = c in 'A'..'Z' || c in 'a'..'z' || c == '_'

    @JvmStatic
    fun isIdentChar(c: Char) = isIdentStart(c) || c in '0'..'9' || c == '-'

    /** Whether [s] is a bare identifier `[A-Za-z_][A-Za-z0-9_-]*`. */
    @JvmStatic
    fun isIdent(s: String) = s.isNotEmpty() && isIdentStart(s[0]) && s.all(::isIdentChar)

    /** The kind of number [s] spells under the strict grammar (§4.5), or null. */
    internal fun numberKind(s: String): NumKind? {
        var i = 0
        fun at(j: Int) = if (j < s.length) s[j] else '\u0000'
        fun digits() {
            while (at(i) in '0'..'9') i++
        }
        if (at(0) == '-') i = 1
        when (at(i)) {
            '0' -> i++
            in '1'..'9' -> digits()
            else -> return null
        }
        if (at(i) == '/') {
            i++
            if (at(i) !in '1'..'9') return null
            digits()
            return if (i == s.length) NumKind.RATIONAL else null
        }
        var float = false
        if (at(i) == '.') {
            val start = ++i
            digits()
            if (i == start) return null
            float = true
        }
        if (at(i) == 'e' || at(i) == 'E') {
            i++
            if (at(i) == '+' || at(i) == '-') i++
            val start = i
            digits()
            if (i == start) return null
            float = true
        }
        return if (i != s.length) null else if (float) NumKind.FLOAT else NumKind.INT
    }

    /** At most 39 digits, the most a signed 128-bit integer has; checked before parsing so huge inputs fail fast. */
    internal fun boundedInt(s: String): BigInteger {
        require(s.length - (if (s.startsWith("-")) 1 else 0) <= 39) { "integer ${brief(s)} is out of range (signed 128-bit)" }
        return BigInteger(s)
    }

    /** [s] shortened for error messages. */
    internal fun brief(s: String) = if (s.length <= 40) s else s.take(40) + "…"

    /** Classify a bare token: keyword, number or string (§4.4). Throws [IllegalArgumentException] on out-of-range numbers. */
    internal fun classify(tok: String): Value = when (tok) {
        "true" -> BoolValue.TRUE
        "false" -> BoolValue.FALSE
        "null" -> NullValue
        else -> when (numberKind(tok)) {
            NumKind.INT -> IntValue(boundedInt(tok).also { require(it.bitLength() <= 127) { "integer ${brief(tok)} is out of range; quote it if it is a string" } })
            NumKind.RATIONAL -> RationalValue(Rational.parse(tok))
            NumKind.FLOAT -> {
                val f = tok.toDouble()
                require(!f.isInfinite()) { "float $tok is out of range; quote it if it is a string, or write @float(\"inf\")" }
                FloatValue(f)
            }
            null -> StringValue(tok)
        }
    }

    /** The value of a scalar typed literal `@name("arg")` (§4.8). */
    internal fun typedLiteral(name: String, arg: String): Value = when (name) {
        "timestamp" -> TimestampValue(parseTimestamp(arg))
        "duration" -> DurationValue(parseDuration(arg))
        "decimal" -> parseDecimal(arg)
        "rational" -> RationalValue(Rational.parse(arg))
        "bytes" -> BytesValue(parseBase64(arg))
        "sealed" -> VariantValue.sealed(parseBase64(arg, "@sealed"))
        "file" -> Reference.File(arg).let { r -> r.problem()?.let { throw IllegalArgumentException(it) } ?: r.toValue() }
        "env" -> Reference.Env(arg).let { r -> r.problem()?.let { throw IllegalArgumentException(it) } ?: r.toValue() }
        "float" -> FloatValue(
            when (arg) {
                "nan" -> Double.NaN
                "inf" -> Double.POSITIVE_INFINITY
                "-inf" -> Double.NEGATIVE_INFINITY
                else -> when (numberKind(arg)) {
                    NumKind.INT, NumKind.FLOAT -> arg.toDouble()
                    else -> throw IllegalArgumentException("invalid @float argument \"$arg\"")
                }
            },
        )
        else -> throw IllegalArgumentException("unknown typed literal @$name")
    }

    /** Standard base64 with padding (RFC 4648 §4). */
    @JvmStatic
    @JvmOverloads
    fun parseBase64(s: String, literal: String = "@bytes"): ByteArray {
        require(BASE64.matches(s)) { "invalid base64 in $literal" }
        val bytes = Base64.getDecoder().decode(s)
        // Reject non-zero unused bits, so every byte string has one spelling.
        require(Base64.getEncoder().encodeToString(bytes) == s) { "invalid base64 in @bytes: non-canonical padding bits" }
        return bytes
    }

    // ------------------------------------------------------------------
    // Timestamps
    // ------------------------------------------------------------------

    /** RFC 3339 `YYYY-MM-DDTHH:MM:SS[.F{1,9}](Z|±HH:MM)` (§4.8). */
    @JvmStatic
    fun parseTimestamp(s: String): Instant {
        val err = { IllegalArgumentException("invalid RFC 3339 timestamp \"$s\"") }
        if (s.length < 20) throw err()
        fun num(from: Int, to: Int): Int {
            if (to > s.length || !s.substring(from, to).all { it in '0'..'9' }) throw err()
            return s.substring(from, to).toInt()
        }
        if (s[4] != '-' || s[7] != '-' || s[10] != 'T' || s[13] != ':' || s[16] != ':') throw err()
        val (y, mo, d) = Triple(num(0, 4), num(5, 7), num(8, 10))
        val (h, mi, se) = Triple(num(11, 13), num(14, 16), num(17, 19))
        if (y < 1 || h > 23 || mi > 59 || se > 59) throw err()
        val date = try {
            LocalDate.of(y, mo, d)
        } catch (_: DateTimeException) {
            throw err()
        }
        var i = 19
        var nanos = 0
        if (s[i] == '.') {
            val start = ++i
            while (i < s.length && s[i] in '0'..'9') i++
            if (i == start || i - start > 9) throw err()
            nanos = s.substring(start, i).padEnd(9, '0').toInt()
        }
        val offset = when {
            i < s.length && s[i] == 'Z' && i + 1 == s.length -> 0
            i < s.length && (s[i] == '+' || s[i] == '-') && i + 6 == s.length && s[i + 3] == ':' -> {
                val oh = num(i + 1, i + 3)
                val om = num(i + 4, i + 6)
                if (oh > 23 || om > 59) throw err()
                (oh * 3600 + om * 60) * if (s[i] == '-') -1 else 1
            }
            else -> throw err()
        }
        val secs = date.toEpochDay() * 86_400 + h * 3600 + mi * 60 + se - offset
        return try {
            checkTimestamp(Instant.ofEpochSecond(secs, nanos.toLong()))
        } catch (_: IllegalArgumentException) {
            throw err()
        }
    }

    /** UTC with `Z`; the fraction is omitted when zero, otherwise trailing zeros are trimmed. */
    @JvmStatic
    fun timestampText(t: Instant): String {
        val dt = LocalDateTime.ofEpochSecond(t.epochSecond, 0, ZoneOffset.UTC)
        val sb = StringBuilder()
        sb.append("%04d-%02d-%02dT%02d:%02d:%02d".format(java.util.Locale.ROOT, dt.year, dt.monthValue, dt.dayOfMonth, dt.hour, dt.minute, dt.second))
        if (t.nano != 0) sb.append('.').append("%09d".format(java.util.Locale.ROOT, t.nano).trimEnd('0'))
        return sb.append('Z').toString()
    }

    // ------------------------------------------------------------------
    // Durations
    // ------------------------------------------------------------------

    /** NOVA notation `-?(Nd)?(Nh)?(Nm)?(N[.F]s)?`, or ISO 8601 with exact units (§4.8). */
    @JvmStatic
    fun parseDuration(s: String): Duration {
        if (s.removePrefix("-").startsWith("P")) return parseIsoDuration(s)
        val err = { IllegalArgumentException("invalid duration \"$s\" (expected e.g. 1h30m, 1.5s or PT1H30M)") }
        val neg = s.startsWith("-")
        var i = if (neg) 1 else 0
        var next = 0
        var total = BigInteger.ZERO
        var any = false
        while (i < s.length) {
            val start = i
            while (i < s.length && s[i] in '0'..'9') i++
            if (i == start) throw err()
            val n = boundedInt(s.substring(start, i))
            var frac = 0L
            if (i < s.length && s[i] == '.') {
                val fs = ++i
                while (i < s.length && s[i] in '0'..'9') i++
                if (i == fs || i - fs > 9 || i >= s.length || s[i] != 's') throw err()
                frac = s.substring(fs, i).padEnd(9, '0').toLong()
            }
            if (i >= s.length) throw err()
            val idx = DURATION_UNITS.subList(next, DURATION_UNITS.size).indexOfFirst { it.first == s[i] }
            if (idx < 0) throw err()
            next += idx + 1
            total += n * NS * BigInteger.valueOf(DURATION_UNITS[next - 1].second) + BigInteger.valueOf(frac)
            any = true
            i++
        }
        if (!any) throw err()
        return durationOfNanos(if (neg) total.negate() else total) ?: throw err()
    }

    private fun parseIsoDuration(s: String): Duration {
        val err = { why: String -> IllegalArgumentException("invalid ISO 8601 duration \"$s\": $why") }
        val neg = s.startsWith("-")
        val body = s.removePrefix("-").removePrefix("P")
        val t = body.indexOf('T')
        val date = if (t < 0) body else body.substring(0, t)
        val time = if (t < 0) null else body.substring(t + 1)
        if (time != null && time.isEmpty()) throw err("`T` must be followed by at least one of H, M, S")
        var total = BigInteger.ZERO
        var any = false
        fun part(section: String, units: List<Pair<Char, Long>>, fractionUnit: Char?) {
            var i = 0
            var next = 0
            while (i < section.length) {
                val st = i
                while (i < section.length && section[i] in '0'..'9') i++
                if (i == st) throw err("expected digits")
                val n = boundedInt(section.substring(st, i))
                var frac = 0L
                if (i < section.length && (section[i] == '.' || section[i] == ',')) {
                    val fs = ++i
                    while (i < section.length && section[i] in '0'..'9') i++
                    if (i == fs || i - fs > 9) throw err("a fraction needs 1 to 9 digits")
                    if (i >= section.length || section[i] != fractionUnit) throw err("only seconds may have a fraction")
                    frac = section.substring(fs, i).padEnd(9, '0').toLong()
                }
                if (i >= section.length) throw err("missing unit designator")
                val u = section[i]
                if (u == 'Y' || (u == 'M' && fractionUnit == null)) {
                    throw err("years and months are calendar-dependent and not supported; use days (D) or weeks (W)")
                }
                val idx = units.subList(next, units.size).indexOfFirst { it.first == u }
                if (idx < 0) throw err("unexpected or out-of-order unit")
                next += idx + 1
                total += n * NS * BigInteger.valueOf(units[next - 1].second) + BigInteger.valueOf(frac)
                any = true
                i++
            }
        }
        part(date, ISO_DATE_UNITS, null)
        if (time != null) part(time, ISO_TIME_UNITS, 'S')
        if (!any) throw err("needs at least one component")
        return durationOfNanos(if (neg) total.negate() else total) ?: throw err("out of range")
    }

    /** The duration of [nanos] nanoseconds, or null if its magnitude exceeds `2^63 − 1` seconds. */
    internal fun durationOfNanos(nanos: BigInteger): Duration? {
        val max = BigInteger.valueOf(Long.MAX_VALUE) * NS
        if (nanos.abs() > max) return null
        val (q, r) = nanos.divideAndRemainder(NS).let { (q, r) -> if (r.signum() < 0) (q - BigInteger.ONE) to (r + NS) else q to r }
        return Duration.ofSeconds(q.toLong(), r.toLong())
    }

    internal fun durationNanos(d: Duration): BigInteger = BigInteger.valueOf(d.seconds) * NS + BigInteger.valueOf(d.nano.toLong())

    /** Largest units first (`d h m s`), zero components omitted, `0s` for zero, fraction trimmed. */
    @JvmStatic
    fun durationText(d: Duration): String {
        val total = durationNanos(d)
        if (total.signum() == 0) return "0s"
        val sb = StringBuilder()
        if (total.signum() < 0) sb.append('-')
        var n = total.abs()
        for ((unit, secs) in DURATION_UNITS.dropLast(1)) {
            val size = BigInteger.valueOf(secs) * NS
            if (n >= size) {
                sb.append(n / size).append(unit)
                n %= size
            }
        }
        if (n.signum() > 0) {
            val (whole, frac) = n.divideAndRemainder(NS)
            sb.append(whole)
            if (frac.signum() != 0) sb.append('.').append("%09d".format(java.util.Locale.ROOT, frac.toLong()).trimEnd('0'))
            sb.append('s')
        }
        return sb.toString()
    }

    /** ISO 8601 spelling with days and time units, e.g. `PT1H30M`, `-P1DT0.5S`. */
    @JvmStatic
    fun durationIsoText(d: Duration): String {
        val total = durationNanos(d)
        val sb = StringBuilder()
        if (total.signum() < 0) sb.append('-')
        sb.append('P')
        var n = total.abs()
        val day = BigInteger.valueOf(86_400) * NS
        val days = n / day
        n %= day
        if (days.signum() > 0) sb.append(days).append('D')
        if (n.signum() > 0 || days.signum() == 0) {
            sb.append('T')
            val hour = BigInteger.valueOf(3_600) * NS
            val minute = BigInteger.valueOf(60) * NS
            val h = n / hour
            val m = n / minute % BigInteger.valueOf(60)
            val rem = n % minute
            if (h.signum() > 0) sb.append(h).append('H')
            if (m.signum() > 0) sb.append(m).append('M')
            if (rem.signum() > 0 || (h.signum() == 0 && m.signum() == 0)) {
                val (whole, frac) = rem.divideAndRemainder(NS)
                sb.append(whole)
                if (frac.signum() != 0) sb.append('.').append("%09d".format(java.util.Locale.ROOT, frac.toLong()).trimEnd('0'))
                sb.append('S')
            }
        }
        return sb.toString()
    }

    // ------------------------------------------------------------------
    // Decimals and floats
    // ------------------------------------------------------------------

    /** `-?D+(.D+)?([eE][+-]?D+)?`, normalized (§2.3, §4.8). */
    @JvmStatic
    fun parseDecimal(s: String): DecimalValue {
        val m = DECIMAL.matchEntire(s) ?: throw IllegalArgumentException("invalid decimal literal \"${brief(s)}\"")
        // Build from the significant digits only, so long runs of zeros stay cheap and long coefficients fail fast.
        val neg = s.startsWith("-")
        val intPart = s.substring(if (neg) 1 else 0).substringBefore('.').substringBefore('e').substringBefore('E')
        val frac = m.groupValues[1].removePrefix(".")
        val all = intPart + frac
        val sig = all.trimStart('0').trimEnd('0')
        if (sig.isEmpty()) return DecimalValue(BigInteger.ZERO, 0)
        require(sig.length <= 39) { "decimal ${brief(s)} exceeds 38 significant digits" }
        val expText = m.groupValues[2].drop(1).removePrefix("+")
        val e = if (expText.isEmpty()) 0L else expText.trimStart('-').trimStart('0').let { d ->
            require(d.length <= 10) { "decimal exponent out of range" }
            (if (d.isEmpty()) 0L else d.toLong()) * if (expText.startsWith("-")) -1 else 1
        }
        val trailing = all.length - all.trimEnd('0').length
        val exp = e - frac.length + trailing
        require(exp in Int.MIN_VALUE..Int.MAX_VALUE) { "decimal exponent out of range" }
        return DecimalValue(BigInteger(if (neg) "-$sig" else sig), exp.toInt())
    }

    /** Positional when `0 ≤ e ≤ 6`, or `e < 0` with at most five zeros after the point; otherwise `<c>e<e>`. */
    @JvmStatic
    fun decimalText(d: DecimalValue): String {
        val sign = if (d.coefficient.signum() < 0) "-" else ""
        val digits = d.coefficient.abs().toString()
        val exp = d.exponent.toLong()
        val n = digits.length.toLong()
        return when {
            exp in 0..6 -> sign + digits + "0".repeat(exp.toInt())
            exp < 0 && n + exp >= -5 ->
                if (n + exp > 0) {
                    val at = (n + exp).toInt()
                    sign + digits.substring(0, at) + "." + digits.substring(at)
                } else {
                    sign + "0." + "0".repeat((-(n + exp)).toInt()) + digits
                }
            else -> "$sign${digits}e$exp"
        }
    }

    /**
     * The canonical float spelling: shortest round-trip digits, scientific when the decimal exponent
     * is < −4 or ≥ 16, always containing `.` or `e`; non-finite values as `@float(...)`.
     */
    @JvmStatic
    fun floatText(f: Double): String {
        if (f.isNaN()) return "@float(\"nan\")"
        if (f.isInfinite()) return if (f > 0) "@float(\"inf\")" else "@float(\"-inf\")"
        val sign = if (f < 0 || (f == 0.0 && 1.0 / f < 0)) "-" else ""
        if (f == 0.0) return "${sign}0.0"
        // shortcut: Double.toString is shortest-round-trip only from JDK 19 (JDK-4511638); on JDK 17
        // the canonical text of some floats has extra digits (still exact). Port Ryu if that matters.
        val d = BigDecimal(Math.abs(f).toString()).stripTrailingZeros()
        val digits = d.unscaledValue().toString()
        val exp = digits.length - d.scale() - 1
        return if (exp < -4 || exp >= 16) {
            sign + digits[0] + (if (digits.length > 1) "." + digits.substring(1) else "") + "e" + exp
        } else {
            val plain = d.toPlainString()
            sign + if ('.' in plain) plain else "$plain.0"
        }
    }

    // ------------------------------------------------------------------
    // Strings
    // ------------------------------------------------------------------

    /** [s] as a quoted string literal with the minimal escapes. */
    @JvmStatic
    fun quote(s: String): String {
        val sb = StringBuilder(s.length + 2).append('"')
        for (c in s) {
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c.code < 0x20 || c.code == 0x7f -> sb.append("\\u%04x".format(java.util.Locale.ROOT, c.code))
                else -> sb.append(c)
            }
        }
        return sb.append('"').toString()
    }

    /** Whether [s] must be quoted in every context. */
    private fun commonUnsafe(s: String) = s.isEmpty() ||
        s[0] in RESERVED_START ||
        s.startsWith("...") ||
        s.startsWith('﻿') ||
        s.any { Character.isISOControl(it) } ||
        s.contains(":#") ||
        runCatching { classify(s) }.getOrNull() !is StringValue

    private fun isAsciiWhitespace(c: Char) = c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000C'

    /** Whether [s] can be written as a bare flow word. */
    internal fun wordSafe(s: String) = !commonUnsafe(s) && s != "-" && !s.endsWith(':') && s.none { isAsciiWhitespace(it) || it in ",[]{}()\"" }

    /** Whether [s] can be written as a plain block scalar. */
    internal fun plainSafe(s: String) = !commonUnsafe(s) && s.trim() == s && !s.endsWith(':') && !s.contains(": ") && !s.contains(" #") && !startsListItem(s)

    internal fun startsListItem(t: String) = t == "-" || t.startsWith("- ") || t.startsWith("-\t")

    /** A key as written: bare identifier or quoted string. */
    @JvmStatic
    fun keyText(k: String) = if (isIdent(k)) k else quote(k)
}
