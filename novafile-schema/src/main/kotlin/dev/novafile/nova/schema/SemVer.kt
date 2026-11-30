package dev.novafile.nova.schema

import java.math.BigInteger

/** A SemVer 2.0.0 version (§6.7). Equality and [compareTo] follow precedence; build metadata is ignored by both. */
class SemVer private constructor(
    val major: BigInteger,
    val minor: BigInteger,
    val patch: BigInteger,
    val pre: List<String>,
    private val text: String,
) : Comparable<SemVer> {
    val isPrerelease get() = pre.isNotEmpty()

    override fun compareTo(other: SemVer): Int {
        major.compareTo(other.major).takeIf { it != 0 }?.let { return it }
        minor.compareTo(other.minor).takeIf { it != 0 }?.let { return it }
        patch.compareTo(other.patch).takeIf { it != 0 }?.let { return it }
        if (pre.isEmpty() || other.pre.isEmpty()) return other.pre.size.coerceAtMost(1) - pre.size.coerceAtMost(1)
        for ((a, b) in pre.zip(other.pre)) {
            val an = a.all(Char::isDigit)
            val bn = b.all(Char::isDigit)
            val o = when {
                an && bn -> BigInteger(a).compareTo(BigInteger(b))
                an -> -1
                bn -> 1
                else -> a.compareTo(b)
            }
            if (o != 0) return o
        }
        return pre.size.compareTo(other.pre.size)
    }

    override fun equals(other: Any?) = other is SemVer && compareTo(other) == 0
    override fun hashCode() = listOf(major, minor, patch, pre).hashCode()
    override fun toString() = text

    companion object {
        private val IDENT = Regex("[0-9A-Za-z-]+")

        /** Parse `MAJOR.MINOR.PATCH[-pre][+build]`. Throws [IllegalArgumentException]. */
        @JvmStatic
        fun parse(s: String): SemVer {
            fun fail(m: String): Nothing = throw IllegalArgumentException("invalid SemVer 2.0.0 version \"$s\": $m")
            fun numeric(t: String, what: String): BigInteger {
                if (t.isEmpty() || !t.all { it in '0'..'9' }) fail("$what must be a non-negative integer, got \"$t\"")
                if (t.length > 1 && t.startsWith("0")) fail("$what must not have leading zeros, got \"$t\"")
                if (t.length > 20) fail("$what is too large: \"$t\"")
                return BigInteger(t)
            }
            val rest = s.substringBefore('+')
            if ('+' in s && !s.substringAfter('+').split('.').all { IDENT.matches(it) }) fail("build metadata identifiers must be non-empty [0-9A-Za-z-]")
            val core = rest.substringBefore('-')
            val pre = if ('-' in rest) rest.substringAfter('-').split('.') else emptyList()
            for (id in pre) {
                if (!IDENT.matches(id)) fail("pre-release identifiers must be non-empty [0-9A-Za-z-]")
                if (id.all(Char::isDigit)) numeric(id, "numeric pre-release identifier")
            }
            val parts = core.split('.')
            if (parts.size != 3) fail("expected MAJOR.MINOR.PATCH")
            return SemVer(numeric(parts[0], "major"), numeric(parts[1], "minor"), numeric(parts[2], "patch"), pre, s)
        }
    }
}

/** A schema reference `name@MAJOR.MINOR.PATCH[#fingerprint]` (§6.7). */
data class SchemaRef(val name: String, val version: SemVer, val fingerprint: String? = null) {
    override fun toString() = "$name@$version" + (fingerprint?.let { "#$it" } ?: "")

    companion object {
        private val FINGERPRINT = Regex("[0-9a-f]{16}")

        /** Parse a reference. Throws [IllegalArgumentException]. */
        @JvmStatic
        fun parse(s: String): SchemaRef {
            val body = s.substringBefore('#')
            val fp = if ('#' in s) s.substringAfter('#') else null
            require(fp == null || FINGERPRINT.matches(fp)) { "invalid fingerprint \"$fp\" (expected 16 lowercase hex digits)" }
            val at = body.lastIndexOf('@')
            require(at >= 0) { "schema reference \"$s\" must be `name@MAJOR.MINOR.PATCH`" }
            val name = body.substring(0, at)
            require(validName(name)) {
                "invalid schema name \"$name\" (a local name such as `infrastructure`, or a domain and a path such as `acme.example/billing/invoice`)"
            }
            return SchemaRef(name, SemVer.parse(body.substring(at + 1)), fp)
        }

        /** A local name (`infrastructure`) or a domain with a path (`acme.example/billing/invoice`). */
        @JvmStatic
        fun validName(n: String): Boolean {
            fun alnum(c: Char) = c in 'a'..'z' || c in '0'..'9'
            fun segment(s: String) = s.isNotEmpty() && alnum(s[0]) && s.all { alnum(it) || it in "-_." }
            fun label(l: String) = l.length in 1..63 && alnum(l[0]) && alnum(l.last()) && l.all { alnum(it) || it == '-' }
            if (n.isEmpty() || n.length > 255) return false
            val segs = n.split('/')
            val first = segs[0]
            val rest = segs.drop(1)
            if (!rest.all(::segment)) return false
            return if ('.' in first) {
                val labels = first.split('.')
                first.length <= 253 && labels.all(::label) && labels.last().first() in 'a'..'z' && rest.isNotEmpty()
            } else {
                first.isNotEmpty() && first[0] in 'a'..'z' && first.all { alnum(it) || it == '-' || it == '_' }
            }
        }
    }
}
