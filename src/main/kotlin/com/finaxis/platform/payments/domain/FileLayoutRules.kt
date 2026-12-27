package com.finaxis.platform.payments.domain

/** What a layout must state for its kind of file, so that no import discovers it too late. */
object FileLayoutRules {
    internal const val MAX_COLUMNS = 60
    private const val MAX_POSITION = 200
    private val WRITTEN = setOf(FileKind.PAYOUT_BATCH, FileKind.CHECKOFF_SCHEDULE)
    private const val POSITION_NOT_USED =
        "A position is only for a file that is read and has no header line."
    private const val TWICE = "A header or a position is stated twice."

    private val REQUIRED =
        mapOf(
            FileKind.STATEMENT to setOf(ColumnMeaning.BOOKED_DATE, ColumnMeaning.REFERENCE),
            FileKind.PAYOUT_BATCH to
                setOf(ColumnMeaning.ACCOUNT, ColumnMeaning.AMOUNT, ColumnMeaning.REFERENCE),
            FileKind.CHECKOFF_SCHEDULE to setOf(ColumnMeaning.PAYROLL_NUMBER, ColumnMeaning.AMOUNT),
            FileKind.CHECKOFF_REMITTANCE to
                setOf(ColumnMeaning.PAYROLL_NUMBER, ColumnMeaning.AMOUNT),
        )

    private val OPTIONAL =
        mapOf(
            FileKind.STATEMENT to
                setOf(
                    ColumnMeaning.VALUE_DATE,
                    ColumnMeaning.AMOUNT,
                    ColumnMeaning.MONEY_IN,
                    ColumnMeaning.MONEY_OUT,
                    ColumnMeaning.DIRECTION,
                    ColumnMeaning.BALANCE,
                    ColumnMeaning.STATUS,
                    ColumnMeaning.DETAILS,
                    ColumnMeaning.COUNTERPARTY,
                    ColumnMeaning.MEMBER_NUMBER,
                ),
            FileKind.PAYOUT_BATCH to
                setOf(
                    ColumnMeaning.SEQUENCE,
                    ColumnMeaning.BENEFICIARY_NAME,
                    ColumnMeaning.BANK_CODE,
                    ColumnMeaning.BRANCH_CODE,
                    ColumnMeaning.PURPOSE,
                    ColumnMeaning.FIXED_TEXT,
                ),
            FileKind.CHECKOFF_SCHEDULE to
                setOf(
                    ColumnMeaning.MEMBER_NAME,
                    ColumnMeaning.EMPLOYER_CODE,
                    ColumnMeaning.PERIOD,
                    ColumnMeaning.FIXED_TEXT,
                ),
            FileKind.CHECKOFF_REMITTANCE to
                setOf(ColumnMeaning.MEMBER_NAME, ColumnMeaning.REASON),
        )

    /** The first thing wrong with [layout] for a [kind] of file in [format], or null. */
    fun problem(
        kind: FileKind,
        format: FileFormat,
        layout: FileLayout?,
    ): String? =
        when {
            format != FileFormat.CSV -> {
                standardProblem(kind, format, layout)
            }

            layout == null -> {
                "A CSV file needs a layout."
            }

            else -> {
                columnProblem(kind, layout)
                    ?: placeProblem(kind, layout)
                    ?: FileLayoutTextRules.textProblem(layout)
                    ?: FileLayoutTextRules.numberProblem(layout)
                    ?: FileLayoutDirectionRules.problem(kind, layout)
                    ?: FileLayoutTextRules.dateProblem(kind, layout)
            }
        }

    private fun standardProblem(
        kind: FileKind,
        format: FileFormat,
        layout: FileLayout?,
    ): String? =
        when {
            kind != FileKind.STATEMENT -> {
                "Only a statement may be in the format ${format.name}."
            }

            layout != null -> {
                "The format ${format.name} is a published standard and takes no layout."
            }

            else -> {
                null
            }
        }

    private fun columnProblem(
        kind: FileKind,
        layout: FileLayout,
    ): String? {
        val foreign = layout.meanings() - REQUIRED.getValue(kind) - OPTIONAL.getValue(kind)
        val missing = REQUIRED.getValue(kind) - layout.meanings()
        val once = layout.columns.filterNot { it.meaning == ColumnMeaning.FIXED_TEXT }
        return when {
            layout.columns.size > MAX_COLUMNS -> "A layout has at most $MAX_COLUMNS columns."
            missing.isNotEmpty() -> "A column is missing: ${missing.first().name}."
            foreign.isNotEmpty() -> "This kind of file has no column ${foreign.first().name}."
            once.size != once.distinctBy { it.meaning }.size -> "A column is stated twice."
            else -> null
        }
    }

    private fun placeProblem(
        kind: FileKind,
        layout: FileLayout,
    ): String? {
        val headers = layout.columns.mapNotNull { it.header }
        val positions = layout.columns.mapNotNull { it.position }
        val problem =
            if (layout.hasHeader) {
                headerProblem(layout, headers)
            } else {
                unheadedProblem(kind, layout, headers, positions)
            }
        return when {
            problem != null -> problem
            layout.hasHeader && positions.isNotEmpty() -> POSITION_NOT_USED
            !headers.areDistinct() || !positions.areDistinct() -> TWICE
            else -> null
        }
    }

    private fun headerProblem(
        layout: FileLayout,
        headers: List<String>,
    ): String? =
        "Every column needs its header, of 1 to ${FileLayoutTextRules.MAX_TEXT} characters."
            .takeUnless {
                headers.size == layout.columns.size &&
                    headers.all(FileLayoutTextRules::isShortText)
            }

    /** A file we write needs no position: its columns are written in the order they are stated. */
    private fun unheadedProblem(
        kind: FileKind,
        layout: FileLayout,
        headers: List<String>,
        positions: List<Int>,
    ): String? {
        val placed =
            positions.size == layout.columns.size && positions.all { it in 1..MAX_POSITION }
        return when {
            headers.isNotEmpty() -> {
                "The file has no header line: give each column its position."
            }

            kind in WRITTEN -> {
                POSITION_NOT_USED.takeIf { positions.isNotEmpty() }
            }

            else -> {
                "Every column needs its position, from 1 to $MAX_POSITION.".takeUnless { placed }
            }
        }
    }

    private fun <T> List<T>.areDistinct(): Boolean = distinct().size == size
}
