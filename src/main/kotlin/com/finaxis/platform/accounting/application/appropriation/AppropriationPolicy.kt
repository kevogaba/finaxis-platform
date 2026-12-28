package com.finaxis.platform.accounting.application.appropriation

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AppropriationLine
import com.finaxis.platform.accounting.domain.AppropriationLineKind
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.SurplusSource
import com.finaxis.platform.common.application.InvalidOperationException
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.util.UUID

/** The pure rules of a surplus appropriation (#524, ADR 0061 D11). */
internal object AppropriationPolicy {
    /** The most transfers beside the statutory one that one appropriation carries. */
    const val MAX_TRANSFERS = 20

    private const val PERCENT_PLACES = 2
    private const val MONTHS_IN_YEAR = 12L

    /**
     * The least the statutory reserve must take: nothing for a loss or a break-even year, else
     * [percent] of [netSurplus], rounded up at the currency's minor unit so the share is never
     * short.
     */
    fun minimumTransfer(
        netSurplus: BigDecimal,
        percent: BigDecimal,
        fractionDigits: Int,
    ): BigDecimal =
        if (netSurplus.signum() <= 0) {
            BigDecimal.ZERO
        } else {
            netSurplus
                .multiply(percent)
                .movePointLeft(PERCENT_PLACES)
                .setScale(fractionDigits, RoundingMode.CEILING)
        }

    /**
     * Whether two year ends are less than twelve months apart, counted from the earlier one, so
     * that 29 February and the 28 February a year later are consecutive. Two 52-week year ends
     * 364 days apart are therefore too close.
     */
    fun lessThanAYearApart(
        one: LocalDate,
        other: LocalDate,
    ): Boolean = maxOf(one, other).isBefore(minOf(one, other).plusMonths(MONTHS_IN_YEAR))

    /** The AGM follows the year end and the posting follows the AGM. */
    fun requireDates(
        yearEnd: LocalDate,
        agmDate: LocalDate,
        postingDate: LocalDate,
    ) {
        if (!agmDate.isAfter(yearEnd) || postingDate.isBefore(agmDate)) {
            throw InvalidOperationException(
                code = PostingErrorCodes.APPROPRIATION_DATES_INVALID,
                safeDetail =
                    "The AGM must be after the year end, and the posting date on or after the AGM.",
            )
        }
    }

    /** A declared surplus is sent with `DECLARED` and only with it (R6). */
    fun requireDeclaredFigure(
        source: SurplusSource,
        declared: BigDecimal?,
    ) {
        if ((source == SurplusSource.DECLARED) != (declared != null)) {
            throw InvalidOperationException(
                code = PostingErrorCodes.APPROPRIATION_SURPLUS_SOURCE_INVALID,
                safeDetail =
                    "Send a declared net surplus with the DECLARED source, and none with LEDGER.",
            )
        }
    }

    /**
     * Refuses lines that are absent, too many, not positive within the minor unit, or on an account
     * that may not take them. [accounts] holds every account the lines name. A refusal names the
     * line number, never an amount.
     */
    fun requireLines(
        lines: List<AppropriationLine>,
        accounts: Map<UUID, GlAccount>,
        functionalCurrency: String,
        fractionDigits: Int,
    ) {
        val transfers = lines.count { it.kind == AppropriationLineKind.RESERVE_TRANSFER }
        val single =
            listOf(AppropriationLineKind.DIVIDEND, AppropriationLineKind.DEPOSIT_INTEREST)
        if (lines.isEmpty() ||
            transfers > MAX_TRANSFERS ||
            single.any { kind -> lines.count { it.kind == kind } > 1 }
        ) {
            throw invalidLines(
                "An appropriation has at least one line, at most $MAX_TRANSFERS transfers and " +
                    "one line each for the dividend and the deposit interest.",
            )
        }
        for (line in lines) {
            val amountValid =
                line.amount.signum() > 0 &&
                    line.amount.stripTrailingZeros().scale() <= fractionDigits
            val account = accounts.getValue(line.accountId)
            if (!amountValid || !canTake(line.kind, account, functionalCurrency)) {
                throw invalidLines(
                    "Line ${line.lineNumber} needs a positive amount within the currency's minor " +
                        "unit and an active, postable equity account in the functional currency " +
                        "that is not a control, retained-earnings or statutory-reserve account.",
                )
            }
        }
    }

    private fun canTake(
        kind: AppropriationLineKind,
        account: GlAccount,
        functionalCurrency: String,
    ): Boolean =
        when (kind) {
            AppropriationLineKind.STATUTORY_RESERVE -> {
                account.designation == GlAccountDesignation.STATUTORY_RESERVE && account.isPostable
            }

            AppropriationLineKind.RESERVE_TRANSFER,
            AppropriationLineKind.DIVIDEND,
            AppropriationLineKind.DEPOSIT_INTEREST,
            -> {
                canTakeTransfer(account, functionalCurrency)
            }
        }

    private fun canTakeTransfer(
        account: GlAccount,
        functionalCurrency: String,
    ): Boolean =
        account.isPostable &&
            account.accountClass == AccountClass.EQUITY &&
            account.currencyCode == functionalCurrency &&
            !account.isControlAccount &&
            account.designation != GlAccountDesignation.RETAINED_EARNINGS &&
            account.designation != GlAccountDesignation.STATUTORY_RESERVE

    private fun invalidLines(detail: String) =
        InvalidOperationException(
            code = PostingErrorCodes.APPROPRIATION_LINES_INVALID,
            safeDetail = detail,
        )
}
