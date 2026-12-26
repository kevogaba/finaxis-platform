package com.finaxis.platform.member.application.imports

import com.finaxis.platform.member.domain.FreeText
import com.finaxis.platform.member.domain.ImportCode
import com.finaxis.platform.member.domain.ImportRecordType
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle

private val DATE: DateTimeFormatter =
    DateTimeFormatter.ofPattern("dd-MM-uuuu").withResolverStyle(ResolverStyle.STRICT)
private val EARLIEST = LocalDate.of(1900, 1, 1)
private val LATEST = LocalDate.of(9999, 12, 31)

/**
 * One line of the file, read cell by cell by column name. A cell that is refused is recorded and
 * read as absent. The string form holds no cell.
 */
class ImportLine(
    val line: Int,
    val type: ImportRecordType,
    private val cells: List<String>,
    private val issues: ImportIssues,
) {
    /** The member number this line is about, once read. */
    var member: String? = null

    /** Records [code] about [column] of this line. */
    fun report(
        code: ImportCode,
        column: String? = null,
    ) = issues.add(line, code, column, member)

    /** Refuses cells beyond the record type's columns that hold anything. */
    fun requireNoExtraCells() {
        if (cells.drop(type.columns.size + 1).any { it.isNotBlank() }) {
            report(ImportCode.TOO_MANY_COLUMNS)
        }
    }

    /** The trimmed cell as stated, unjudged, or null when blank. */
    fun peek(column: String): String? =
        FreeText.trim(cells.getOrElse(type.columns.indexOf(column) + 1) { "" }).ifEmpty { null }

    /** The trimmed cell, or null when blank or refused. */
    fun optional(
        column: String,
        max: Int,
    ): String? {
        val index = type.columns.indexOf(column) + 1
        check(index > 0) { "$type has no column $column" }
        val value = FreeText.trim(cells.getOrElse(index) { "" })
        return when {
            value.isEmpty() -> {
                null
            }

            !FreeText.isClean(value) -> {
                refuse(ImportCode.INVALID_VALUE, column)
            }

            value.codePointCount(0, value.length) > max -> {
                refuse(ImportCode.TEXT_TOO_LONG, column)
            }

            else -> {
                value
            }
        }
    }

    /** [optional], reporting a missing cell. */
    fun required(
        column: String,
        max: Int,
    ): String? =
        optional(column, max) ?: run {
            // Blank as `optional` judges it; a cell refused there is already reported.
            if (peek(column) == null) report(ImportCode.REQUIRED, column)
            null
        }

    /** A `dd-MM-yyyy` date, or null when blank or refused. */
    fun date(column: String): LocalDate? {
        val text = optional(column, DATE_LENGTH) ?: return null
        val date =
            try {
                LocalDate.parse(text, DATE)
            } catch (ignored: DateTimeParseException) {
                null
            }
        return date?.takeIf { it in EARLIEST..LATEST }
            ?: refuse(ImportCode.INVALID_VALUE, column)
    }

    /** A constant of [T], or null when blank or refused. */
    inline fun <reified T : Enum<T>> constant(column: String): T? {
        val text = optional(column, CONSTANT_LENGTH) ?: return null
        return enumValues<T>().firstOrNull { it.name == text.uppercase() }
            ?: refuse(ImportCode.INVALID_VALUE, column)
    }

    /** Reports [code] about [column] and reads the cell as absent. */
    fun refuse(
        code: ImportCode,
        column: String,
    ): Nothing? {
        report(code, column)
        return null
    }

    override fun toString(): String = "ImportLine($line, $type)"

    /** Cell length bounds used by the readers. */
    companion object {
        const val CONSTANT_LENGTH = 30
        private const val DATE_LENGTH = 10
    }
}
