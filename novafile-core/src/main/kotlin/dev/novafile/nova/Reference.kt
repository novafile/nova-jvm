package dev.novafile.nova

/** A value that a loader fetches from outside the document (proposal 0013): `@file("path")` or `@env("NAME")`. */
sealed interface Reference {
    /** The argument as written: the path or the variable name. */
    val argument: String

    /** `@file("path")`: a file under the secrets directory the loader is given. */
    data class File(val path: String) : Reference {
        override val argument get() = path
    }

    /** `@env("NAME")`: an environment variable. */
    data class Env(val name: String) : Reference {
        override val argument get() = name
    }

    /** The reference as written, `@file("…")` or `@env("…")`. */
    fun text(): String = "${tag()}(${Scalars.quote(argument)})"

    /** The reference as a value. */
    fun toValue(): VariantValue = VariantValue(tag(), StringValue(argument))

    /**
     * Why the argument is not allowed, or null: an environment name is `[A-Za-z_][A-Za-z0-9_]*`; a path is
     * relative, of `[-._A-Za-z0-9]` parts joined by `/`, none of them empty, `.` or `..`.
     */
    fun problem(): String? = when (this) {
        is Env -> {
            val ok = name.isNotEmpty() && (name[0].isAsciiLetter() || name[0] == '_') && name.all { it.isAsciiLetter() || it in '0'..'9' || it == '_' }
            if (ok) null else "${text()}: not an environment variable name"
        }
        is File -> {
            val bad = path.isEmpty() || path.length > 1024 ||
                !path.all { it.isAsciiLetter() || it in '0'..'9' || it in "-._/" } ||
                path.split('/').any { it.isEmpty() || it == "." || it == ".." }
            if (bad) "${text()}: needs a relative path of letters, digits, `-`, `.`, `_` and `/`, without empty, `.` or `..` parts" else null
        }
    }

    private fun tag() = if (this is File) VariantValue.FILE_TAG else VariantValue.ENV_TAG

    companion object {
        /** The reference [v] is, or null. */
        @JvmStatic
        fun of(v: Value): Reference? {
            val p = ((v as? VariantValue)?.payload as? StringValue)?.value ?: return null
            return when (v.tag) {
                VariantValue.FILE_TAG -> File(p)
                VariantValue.ENV_TAG -> Env(p)
                else -> null
            }
        }

        private fun Char.isAsciiLetter() = this in 'a'..'z' || this in 'A'..'Z'
    }
}
