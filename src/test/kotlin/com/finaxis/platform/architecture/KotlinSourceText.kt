package com.finaxis.platform.architecture

/**
 * A small lexer over Kotlin source text, for the rules that must read the source rather than the
 * bytecode (a `const val` is inlined, and an SQL string is just a string to ArchUnit).
 *
 * It knows exactly enough Kotlin to tell code from comments and string literals: line and block
 * comments, `"..."` with escapes and `${...}` templates, `"""..."""` raw strings and character
 * literals, and block comments nest as in Kotlin. It is not a parser, and a construct it does not
 * model can mislead it: a template expression's braces are counted without skipping a string
 * literal inside it, so `${"}"}` ends the template early. Production code has none.
 */
object KotlinSourceText {
    /** One string literal: where it starts and ends in the source, and its text. */
    data class Literal(
        val start: Int,
        val end: Int,
        val text: String,
    )

    /**
     * [source] with every comment and every string or character literal replaced by spaces, so
     * offsets and line numbers are unchanged and only code remains.
     */
    fun codeOnly(source: String): String {
        val out = StringBuilder(source)
        tokens(source).forEach { (start, end) ->
            for (i in start until end) {
                if (out[i] != '\n') out.setCharAt(i, ' ')
            }
        }
        return out.toString()
    }

    /**
     * The string literals of [source], each template expression (`${...}`, `$name`) replaced by
     * `$X`, and a run of literals joined only by `+` merged into one.
     */
    fun stringLiterals(source: String): List<Literal> {
        val literals =
            tokens(source)
                .filter { (start, _, kind) -> kind == Kind.STRING || kind == Kind.RAW_STRING }
                .map { (start, end, kind) ->
                    val quote = if (kind == Kind.RAW_STRING) RAW_QUOTE.length else 1
                    Literal(
                        start,
                        end,
                        withoutTemplates(source.substring(start + quote, end - quote)),
                    )
                }
        val merged = mutableListOf<Literal>()
        literals.forEach { literal ->
            val previous = merged.lastOrNull()
            if (previous != null && JOINED.matches(source.substring(previous.end, literal.start))) {
                merged[merged.lastIndex] =
                    Literal(previous.start, literal.end, previous.text + literal.text)
            } else {
                merged += literal
            }
        }
        return merged
    }

    /** The 1-based line of [offset] in [source]. */
    fun lineOf(
        source: String,
        offset: Int,
    ): Int = source.substring(0, offset).count { it == '\n' } + 1

    private enum class Kind { COMMENT, STRING, RAW_STRING, CHAR }

    private data class Token(
        val start: Int,
        val end: Int,
        val kind: Kind,
    )

    private fun tokens(source: String): List<Token> {
        val found = mutableListOf<Token>()
        var i = 0
        while (i < source.length) {
            val token = tokenAt(source, i)
            if (token == null) {
                i++
            } else {
                found += token
                i = token.end
            }
        }
        return found
    }

    /** The comment or literal starting at [i], or `null` when [i] is code. */
    private fun tokenAt(
        source: String,
        i: Int,
    ): Token? =
        when {
            source.startsWith("//", i) -> {
                Token(i, endOf(source, source.indexOf('\n', i), 0), Kind.COMMENT)
            }

            source.startsWith("/*", i) -> {
                Token(i, blockCommentEnd(source, i), Kind.COMMENT)
            }

            source.startsWith(RAW_QUOTE, i) -> {
                Token(i, rawStringEnd(source, i), Kind.RAW_STRING)
            }

            source[i] == '"' -> {
                Token(i, stringEnd(source, i), Kind.STRING)
            }

            source[i] == '\'' -> {
                val escaped = source[i + 1] == '\\'
                Token(i, source.indexOf('\'', if (escaped) i + 3 else i + 2) + 1, Kind.CHAR)
            }

            else -> {
                null
            }
        }

    /**
     * The offset just past the end of the block comment opened at [open], or the end of
     * [source] when it is unterminated. Kotlin block comments nest, and so does this count.
     */
    private fun blockCommentEnd(
        source: String,
        open: Int,
    ): Int {
        var depth = 0
        var j = open
        while (j < source.length) {
            when {
                source.startsWith("/*", j) -> depth++.also { j++ }
                source.startsWith("*/", j) -> if (--depth == 0) return j + 2 else j++
            }
            j++
        }
        return source.length
    }

    /** [found] plus [width], or the end of [source] when [found] is `-1` (unterminated). */
    private fun endOf(
        source: String,
        found: Int,
        width: Int,
    ): Int = if (found < 0) source.length else found + width

    /** The offset just past the `"""` closing the raw string opened at [open]. */
    private fun rawStringEnd(
        source: String,
        open: Int,
    ): Int {
        var close = source.indexOf(RAW_QUOTE, open + RAW_QUOTE.length)
        // A raw string may end in quotes: `""""` closes on the last three.
        while (close + RAW_QUOTE.length < source.length &&
            source[close + RAW_QUOTE.length] == '"'
        ) {
            close++
        }
        return close + RAW_QUOTE.length
    }

    /** The offset just past the `"` closing the escaped string opened at [open]. */
    private fun stringEnd(
        source: String,
        open: Int,
    ): Int {
        var j = open + 1
        while (source[j] != '"') {
            j =
                when {
                    source[j] == '\\' -> j + 2
                    source.startsWith("\${", j) -> templateEnd(source, j)
                    else -> j + 1
                }
        }
        return j + 1
    }

    /** The offset just past the `}` closing the `${` template opened at [open]. */
    private fun templateEnd(
        source: String,
        open: Int,
    ): Int {
        var depth = 0
        var j = open + 1
        do {
            when (source[j]) {
                '{' -> depth++
                '}' -> depth--
            }
            j++
        } while (depth > 0)
        return j
    }

    private fun withoutTemplates(text: String): String {
        val out = StringBuilder()
        var j = 0
        while (j < text.length) {
            if (text.startsWith("\${", j)) {
                out.append("\$X")
                j = templateEnd(text, j)
            } else {
                out.append(text[j])
                j++
            }
        }
        return SIMPLE_TEMPLATE.replace(out.toString(), "\\\$X")
    }

    private const val RAW_QUOTE = "\"\"\""
    private val JOINED = Regex("""\s*\+\s*""")
    private val SIMPLE_TEMPLATE = Regex("""\$[A-Za-z_][A-Za-z0-9_]*""")
}
