package dev.novafile.nova.schema

import com.google.re2j.Pattern
import com.google.re2j.PatternSyntaxException

/**
 * An I-Regexp (RFC 9485) as `@pattern` takes it (§6.1), matched against the whole string.
 *
 * The pattern is checked against the I-Regexp grammar, so other dialects' syntax (`\d`, `(?:`, lazy
 * quantifiers, anchors) is rejected, then translated to RE2 syntax and run on RE2J, whose matching is
 * linear in the input (§12): patterns come from schemas, inputs from untrusted documents.
 */
class IRegexp private constructor(val source: String, private val compiled: Pattern) {
    /** Whether the whole of [s] matches. */
    fun matches(s: String): Boolean = compiled.matches(s)

    override fun equals(other: Any?) = other is IRegexp && other.source == source
    override fun hashCode() = source.hashCode()
    override fun toString() = source

    companion object {
        /** Compile [source]; throws [IllegalArgumentException] if it is not a valid I-Regexp. */
        @JvmStatic
        fun compile(source: String): IRegexp {
            val translated = Translator(source).translate()
            val p = try {
                Pattern.compile(translated, Pattern.DOTALL)
            } catch (e: PatternSyntaxException) {
                throw IllegalArgumentException("unsupported pattern: ${e.description}")
            }
            return IRegexp(source, p)
        }
    }

    private class Translator(private val s: String) {
        private var i = 0
        private val out = StringBuilder()

        private fun fail(msg: String): Nothing = throw IllegalArgumentException("$msg at offset $i")
        private fun peek(): Int = if (i < s.length) s.codePointAt(i) else -1
        private fun next(): Int = s.codePointAt(i).also { i += Character.charCount(it) }

        fun translate(): String {
            regexp(0)
            if (i < s.length) fail("unexpected `${s.substring(i, i + 1)}`")
            return out.toString()
        }

        private fun regexp(depth: Int) {
            if (depth > 64) fail("groups nest too deeply")
            branch(depth)
            while (peek() == '|'.code) {
                i++
                out.append('|')
                branch(depth)
            }
        }

        private fun branch(depth: Int) {
            while (true) {
                val c = peek()
                if (c == -1 || c == '|'.code || c == ')'.code) return
                atom(depth)
                quantifier()
            }
        }

        private fun quantifier() {
            when (peek()) {
                '*'.code, '+'.code, '?'.code -> out.appendCodePoint(next())
                '{'.code -> {
                    i++
                    val lo = digits() ?: fail("expected a number in `{…}`")
                    out.append('{').append(lo)
                    if (peek() == ','.code) {
                        i++
                        out.append(',')
                        digits()?.let {
                            if (it.toBigInteger() < lo.toBigInteger()) fail("quantifier bounds out of order")
                            out.append(it)
                        }
                    }
                    if (peek() != '}'.code) fail("expected `}`")
                    i++
                    out.append('}')
                }
                else -> return
            }
            // No lazy or possessive quantifiers, and no stacked quantifiers.
            if (peek().let { it == '?'.code || it == '*'.code || it == '+'.code || it == '{'.code }) fail("a quantifier cannot follow a quantifier")
        }

        private fun digits(): String? {
            val st = i
            while (peek() in '0'.code..'9'.code) i++
            return if (i == st) null else s.substring(st, i)
        }

        private fun atom(depth: Int) {
            when (val c = peek()) {
                '('.code -> {
                    i++
                    if (peek() == '?'.code) fail("`(?` groups are not I-Regexp")
                    out.append("(?:")
                    regexp(depth + 1)
                    if (peek() != ')'.code) fail("expected `)`")
                    i++
                    out.append(')')
                }
                '.'.code -> {
                    i++
                    out.append("[^\\n\\r]")
                }
                '['.code -> charClassExpr()
                '\\'.code -> escape(inClass = false)
                '*'.code, '+'.code, '?'.code, '{'.code, '}'.code, ']'.code -> fail("unexpected `${c.toChar()}`")
                else -> literal(next(), inClass = false)
            }
        }

        /** A literal code point, escaped for RE2 where it would be syntax there. */
        private fun literal(cp: Int, inClass: Boolean) {
            if (cp < 0x80 && !Character.isLetterOrDigit(cp) && cp > 0x20 && (inClass || "^$\\.[]{}()|*+?-".indexOf(cp.toChar()) >= 0)) out.append('\\')
            when (cp) {
                '\n'.code -> out.append("\\n")
                '\r'.code -> out.append("\\r")
                '\t'.code -> out.append("\\t")
                else -> if (cp < 0x20) out.append("\\x{").append(Integer.toHexString(cp)).append('}') else out.appendCodePoint(cp)
            }
        }

        /** `\` escapes: single characters and `\p{…}` / `\P{…}` categories. */
        private fun escape(inClass: Boolean) {
            i++
            val c = if (i < s.length) next() else fail("trailing `\\`")
            when (c) {
                'n'.code -> out.append("\\n")
                'r'.code -> out.append("\\r")
                't'.code -> out.append("\\t")
                'p'.code, 'P'.code -> {
                    if (peek() != '{'.code) fail("expected `{` after \\${c.toChar()}")
                    val end = s.indexOf('}', i)
                    if (end < 0) fail("unterminated category")
                    val cat = s.substring(i + 1, end)
                    if (!CATEGORY.matches(cat)) fail("unknown category \\${c.toChar()}{$cat}")
                    i = end + 1
                    out.append('\\').append(c.toChar()).append('{').append(cat).append('}')
                }
                else -> {
                    if (SINGLE_ESCAPES.indexOf(c.toChar()) < 0 || c >= 0x80) fail("`\\${String(Character.toChars(c))}` is not an I-Regexp escape")
                    literal(c, inClass)
                }
            }
        }

        private fun charClassExpr() {
            i++
            out.append('[')
            if (peek() == '^'.code) {
                i++
                out.append('^')
            }
            var first = true
            while (true) {
                val c = peek()
                when {
                    c == -1 -> fail("unterminated `[`")
                    c == ']'.code && !first -> {
                        i++
                        out.append(']')
                        return
                    }
                    c == '-'.code && (first || s.getOrNull(i + 1) == ']') -> {
                        i++
                        out.append("\\-")
                    }
                    c == '['.code || c == ']'.code || c == '-'.code -> fail("unexpected `${c.toChar()}` in a character class")
                    else -> {
                        if (c == '\\'.code && s.getOrNull(i + 1).let { it == 'p' || it == 'P' }) {
                            escape(inClass = true)
                        } else {
                            ccChar()
                            if (peek() == '-'.code && s.getOrNull(i + 1) != ']') {
                                i++
                                out.append('-')
                                if (peek() == '\\'.code && s.getOrNull(i + 1).let { it == 'p' || it == 'P' }) fail("a range cannot end in a category")
                                ccChar()
                            }
                        }
                    }
                }
                first = false
            }
        }

        private fun ccChar() {
            when (val c = peek()) {
                '\\'.code -> escape(inClass = true)
                '['.code, ']'.code, '-'.code -> fail("unexpected `${c.toChar()}` in a character class")
                else -> literal(next(), inClass = true)
            }
        }

        private companion object {
            const val SINGLE_ESCAPES = "()*+-.?[\\]^{|}"
            val CATEGORY = Regex("L[lmotu]?|M[cen]?|N[dlo]?|P[cdefios]?|Z[lps]?|S[ckmo]?|C[cfno]?")
        }
    }
}
