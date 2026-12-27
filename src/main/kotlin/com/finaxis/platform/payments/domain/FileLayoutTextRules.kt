package com.finaxis.platform.payments.domain

import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The part of [FileLayoutRules] about how a layout writes its texts, numbers and dates. */
internal object FileLayoutTextRules {
    const val MAX_TEXT = 100
    private const val MAX_SKIPPED = 100

    /** Keeps the stored layout, its names and escapes included, inside the 16 KiB of `V113`. */
    private const val MAX_ALL_TEXTS = 5_000
    private val SAMPLE = LocalDateTime.of(2026, 12, 28, 13, 45, 59)
    private val GROUPS = setOf(",", ".", " ", "'")
    private val DECIMALS = setOf(".", ",")

    /** What is wrong with the texts, codes and statuses of [layout], or null. */
    fun textProblem(layout: FileLayout): String? {
        val (fixed, others) = layout.columns.partition { it.meaning == ColumnMeaning.FIXED_TEXT }
        val texts = fixed.all { it.text?.let(::isShortText) == true }
        val hasStatus = ColumnMeaning.STATUS in layout.meanings()
        val codes = layout.inCodes + layout.outCodes + layout.acceptedStatuses
        return when {
            !texts || others.any { it.text != null } -> {
                "A text of 1 to $MAX_TEXT characters goes with fixed text, and only with it."
            }

            hasStatus == layout.acceptedStatuses.isEmpty() -> {
                "A status column and the statuses to accept come together."
            }

            codes.size > FileLayoutRules.MAX_COLUMNS || !codes.all(::isShortText) -> {
                "A code or status has 1 to $MAX_TEXT characters."
            }

            else -> {
                sizeProblem(layout.columns.flatMap { listOfNotNull(it.header, it.text) } + codes)
            }
        }
    }

    private fun sizeProblem(texts: List<String>): String? =
        "The headers, texts and codes together are longer than $MAX_ALL_TEXTS bytes."
            .takeIf { texts.sumOf { text -> text.toByteArray().size } > MAX_ALL_TEXTS }

    /** What is wrong with the skipped lines and the separators of [layout], or null. */
    fun numberProblem(layout: FileLayout): String? {
        val skipped = listOf(layout.skipLines, layout.footerLines)
        val group = layout.groupSeparator
        val groupFits = group == null || group in GROUPS - layout.decimalSeparator
        return when {
            skipped.any { it !in 0..MAX_SKIPPED } -> {
                "At most $MAX_SKIPPED lines are skipped at each end."
            }

            layout.decimalSeparator !in DECIMALS || !groupFits -> {
                "The decimal separator is a point or a comma, and the group separator another."
            }

            else -> {
                null
            }
        }
    }

    /** What is wrong with the date format of [layout] for a [kind] of file, or null. */
    fun dateProblem(
        kind: FileKind,
        layout: FileLayout,
    ): String? {
        val pattern = layout.dateFormat
        return when {
            kind != FileKind.STATEMENT -> {
                "Only a statement has a date format.".takeIf { pattern != null }
            }

            pattern == null || !isShortText(pattern) || !readsDates(pattern) -> {
                "The date format cannot read a whole date."
            }

            else -> {
                null
            }
        }
    }

    /** Whether [pattern] gives back the day of a sample it wrote. */
    private fun readsDates(pattern: String): Boolean =
        try {
            val format = DateTimeFormatter.ofPattern(pattern, Locale.ENGLISH)
            LocalDate.parse(SAMPLE.format(format), format) == SAMPLE.toLocalDate()
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: DateTimeException) {
            false
        }

    /** Whether [text] is a header, a code or a text a layout may hold. */
    fun isShortText(text: String): Boolean =
        text.isNotBlank() && text.length <= MAX_TEXT && text.none(Char::isISOControl)
}
