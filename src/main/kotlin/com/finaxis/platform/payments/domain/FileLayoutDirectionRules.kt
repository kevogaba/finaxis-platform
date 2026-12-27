package com.finaxis.platform.payments.domain

/** The part of [FileLayoutRules] about how a statement tells money in from money out. */
internal object FileLayoutDirectionRules {
    /** The columns that carry the money of a statement, for each way of telling its direction. */
    private val MONEY =
        mapOf(
            AmountDirection.TWO_COLUMNS to
                setOf(ColumnMeaning.MONEY_IN, ColumnMeaning.MONEY_OUT),
            AmountDirection.SIGNED to setOf(ColumnMeaning.AMOUNT),
            AmountDirection.CODE to setOf(ColumnMeaning.AMOUNT, ColumnMeaning.DIRECTION),
        )

    /** What is wrong with the direction of [layout] for a [kind] of file, or null. */
    fun problem(
        kind: FileKind,
        layout: FileLayout,
    ): String? {
        val direction = layout.direction
        val codes = layout.inCodes + layout.outCodes
        return when {
            kind != FileKind.STATEMENT -> {
                "Only a statement has a direction."
                    .takeIf { direction != null || codes.isNotEmpty() }
            }

            direction == null -> {
                "A statement needs a direction."
            }

            else -> {
                moneyProblem(direction, layout) ?: codeProblem(direction, layout)
            }
        }
    }

    private fun moneyProblem(
        direction: AmountDirection,
        layout: FileLayout,
    ): String? {
        val money = MONEY.getValue(direction)
        val missing = money - layout.meanings()
        val extra = MONEY.values.flatten().toSet() - money
        return when {
            missing.isNotEmpty() -> {
                "A column is missing: ${missing.first().name}."
            }

            layout.meanings().any { it in extra } -> {
                "The direction ${direction.name} takes only ${money.joinToString { it.name }}."
            }

            else -> {
                null
            }
        }
    }

    private fun codeProblem(
        direction: AmountDirection,
        layout: FileLayout,
    ): String? {
        val sides = listOf(layout.inCodes, layout.outCodes)
        val differ = layout.inCodes.none { it in layout.outCodes }
        return if (direction == AmountDirection.CODE) {
            "The codes of money in and of money out are both needed, and differ."
                .takeUnless { sides.none(List<String>::isEmpty) && differ }
        } else {
            "Only the direction CODE has codes.".takeUnless { sides.all(List<String>::isEmpty) }
        }
    }
}
