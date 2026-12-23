package com.finaxis.platform.accounting.domain

import java.time.LocalDate
import java.util.UUID

/**
 * The three ways statements and returns group accounts (ADR 0061 D6). A new one needs the
 * `chk_reporting_line_scheme` CHECK and the catalogue key's allowed values too.
 */
enum class ClassificationScheme {
    /** The statement of cash flows. */
    CASH_FLOW,

    /** The statement of changes in equity. */
    EQUITY_COMPONENT,

    /** A line of a regulatory return form. */
    RETURN_LINE,
    ;

    /**
     * Whether an account of [accountClass] is classified under this scheme (ADR 0061 B6). The one
     * source of the rule: the approval check, the service and the completeness report read it.
     */
    fun appliesTo(accountClass: AccountClass): Boolean =
        when (this) {
            CASH_FLOW -> {
                accountClass == AccountClass.ASSET ||
                    accountClass == AccountClass.LIABILITY ||
                    accountClass == AccountClass.EQUITY
            }

            EQUITY_COMPONENT -> {
                accountClass == AccountClass.EQUITY
            }

            RETURN_LINE -> {
                true
            }
        }
}

/** The section of the cash-flow statement a `CASH_FLOW` line belongs to (ADR 0061 B6). */
enum class CashFlowSection {
    /** Cash and cash equivalents. */
    CASH,

    /** Operating activities. */
    OPERATING,

    /** Investing activities. */
    INVESTING,

    /** Financing activities. */
    FINANCING,
}

/** One line of a pack's statement or return (ADR 0061 D7). Reference data, written by migration. */
data class ReportingLine(
    val id: UUID,
    val packId: UUID,
    val scheme: ClassificationScheme,
    val statementCode: String,
    val section: CashFlowSection?,
    val lineCode: String,
    val parentLineId: UUID?,
    val sign: Int,
    val sortOrder: Int,
    val labels: Map<String, String>,
    val effectiveFrom: LocalDate,
    val effectiveTo: LocalDate?,
) {
    /** Whether the line is a line of [packId] in force on [date]. */
    fun isInForce(
        packId: UUID,
        date: LocalDate,
    ): Boolean =
        this.packId == packId &&
            !effectiveFrom.isAfter(date) &&
            effectiveTo?.isBefore(date) != true
}

/** The line one account is classified to under one scheme and form (ADR 0061 D6). */
data class AccountClassification(
    val scheme: ClassificationScheme,
    val statementCode: String,
    val reportingLineId: UUID,
)

/** What a whole-set replacement changes, keyed by scheme and form (ADR 0061 B6). */
data class ClassificationChanges(
    val added: List<AccountClassification>,
    val modified: List<Pair<AccountClassification, AccountClassification>>,
    val deleted: List<AccountClassification>,
) {
    /** Whether nothing changes. */
    val isEmpty: Boolean
        get() = added.isEmpty() && modified.isEmpty() && deleted.isEmpty()

    /** Computes the difference between two sets. */
    companion object {
        /** The changes that turn [current] into [proposed]; an unchanged key is in neither. */
        fun between(
            current: List<AccountClassification>,
            proposed: List<AccountClassification>,
        ): ClassificationChanges {
            val before = current.associateBy { it.scheme to it.statementCode }
            val after = proposed.associateBy { it.scheme to it.statementCode }
            return ClassificationChanges(
                added = proposed.filter { (it.scheme to it.statementCode) !in before },
                modified =
                    proposed.mapNotNull { next ->
                        before[next.scheme to next.statementCode]
                            ?.takeIf { it != next }
                            ?.let { it to next }
                    },
                deleted = current.filter { (it.scheme to it.statementCode) !in after },
            )
        }
    }
}
