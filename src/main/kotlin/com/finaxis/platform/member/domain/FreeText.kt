package com.finaxis.platform.member.domain

/** The rules of a single line of free text, such as a name or a reason. */
object FreeText {
    // Characters of other categories that show as nothing.
    private val INVISIBLE_LETTERS = setOf('\u115F', '\u1160', '\u2800', '\u3164', '\uFFA0')

    private val FORBIDDEN_TYPES =
        setOf(
            Character.CONTROL,
            Character.FORMAT,
            Character.LINE_SEPARATOR,
            Character.PARAGRAPH_SEPARATOR,
            Character.SURROGATE,
        ).map { it.toInt() }.toSet()

    /** Whether [char] shows as blank, the no-break spaces included. */
    fun isBlank(char: Char): Boolean =
        char.isWhitespace() || Character.isSpaceChar(char) || char in INVISIBLE_LETTERS

    /** [raw] without its leading and trailing blanks. */
    fun trim(raw: String): String = raw.trim(::isBlank)

    /** Whether [text] holds only characters that may be shown: no control or format one. */
    fun isClean(text: String): Boolean =
        text.codePoints().noneMatch { Character.getType(it) in FORBIDDEN_TYPES }
}
