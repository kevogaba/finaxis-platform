package com.finaxis.platform.accounting.application.appropriation

import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.FiscalCalendarStore
import com.finaxis.platform.accounting.application.FiscalPeriodStateStore
import com.finaxis.platform.accounting.application.FiscalYearStructureStore
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.opening.OpeningBatchStore
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.reporting.LedgerBalanceSnapshot
import com.finaxis.platform.accounting.domain.AppropriationLine
import com.finaxis.platform.accounting.domain.AppropriationLineKind
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.MoneyPolicy
import com.finaxis.platform.accounting.domain.OpeningBatchStatus
import com.finaxis.platform.accounting.domain.SurplusAppropriation
import com.finaxis.platform.accounting.domain.SurplusSource
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** A transfer to a reserve other than the statutory one, as asked for. */
data class AppropriationTransfer(
    val accountId: UUID,
    val amount: BigDecimal,
)

/**
 * What a maker asks for. The statutory line is an amount and not an account (R8); the year is
 * named by its end date (R7).
 */
data class AppropriationInput(
    val yearEndDate: LocalDate,
    val agmDate: LocalDate,
    val postingDate: LocalDate,
    val surplusSource: SurplusSource,
    val declaredNetSurplus: BigDecimal?,
    val statutoryReserveAmount: BigDecimal?,
    val transfers: List<AppropriationTransfer>,
    val narrative: String?,
    val dividend: AppropriationTransfer? = null,
    /** What the interest on members' deposits may draw on (#593), and the reserve holding it. */
    val depositInterest: AppropriationTransfer? = null,
) {
    /** Every line whose account the maker names. */
    internal val named: List<AppropriationTransfer>
        get() = transfers + listOfNotNull(dividend, depositInterest)
}

/** An input that passed [AppropriationValidator.judge]: its lines and the year's figures. */
data class JudgedAppropriation(
    val lines: List<AppropriationLine>,
    val netSurplus: BigDecimal,
    val fiscalYearId: UUID?,
    val functionalCurrencyCode: String,
)

/** The input a stored appropriation was prepared from, so it can be judged again. */
internal fun SurplusAppropriation.toInput() =
    AppropriationInput(
        yearEndDate = yearEndDate,
        agmDate = agmDate,
        postingDate = postingDate,
        surplusSource = surplusSource,
        declaredNetSurplus = netSurplus.takeIf { surplusSource == SurplusSource.DECLARED },
        statutoryReserveAmount =
            lines
                .firstOrNull { it.kind == AppropriationLineKind.STATUTORY_RESERVE }
                ?.amount,
        transfers =
            lines
                .filter { it.kind == AppropriationLineKind.RESERVE_TRANSFER }
                .map { AppropriationTransfer(it.accountId, it.amount) },
        narrative = narrative,
        dividend = transferOf(AppropriationLineKind.DIVIDEND),
        depositInterest = transferOf(AppropriationLineKind.DEPOSIT_INTEREST),
    )

private fun SurplusAppropriation.transferOf(kind: AppropriationLineKind) =
    lines
        .firstOrNull { it.kind == kind }
        ?.let { AppropriationTransfer(it.accountId, it.amount) }

/**
 * The checks of a surplus appropriation (#524, ADR 0061 D11). [judge] is what every write runs:
 * dates, accounts, then the year and its surplus. [requireRules] is what submission and approval
 * add: one appropriation a year, the pack's minimum on the posting date, and no more than retained
 * earnings holds. Accounts are judged before the year, so an unknown account is named as one.
 */
@Component
@Suppress("LongParameterList")
class AppropriationValidator(
    private val accounts: GlAccountStore,
    private val tenants: AccountingTenantLookup,
    private val businessDates: AccountingBusinessDateLookup,
    private val periods: FiscalPeriodStateStore,
    private val years: FiscalYearStructureStore,
    private val calendar: FiscalCalendarStore,
    private val openings: OpeningBatchStore,
    private val surplus: ClosedYearSurplus,
    private val appropriations: SurplusAppropriationStore,
    private val minimum: ReserveMinimumPolicy,
    private val balances: LedgerBalanceSnapshot,
) {
    /** The dates, the accounts, the statutory account and the surplus of [input]. */
    fun judge(
        organisationId: UUID,
        input: AppropriationInput,
    ): JudgedAppropriation {
        AppropriationPolicy.requireDeclaredFigure(input.surplusSource, input.declaredNetSurplus)
        AppropriationPolicy.requireDates(input.yearEndDate, input.agmDate, input.postingDate)
        val currency = functionalCurrency(organisationId)
        val lines = judgeLines(organisationId, input, currency)
        val year =
            when (input.surplusSource) {
                SurplusSource.LEDGER -> closedYear(organisationId, input.yearEndDate)
                SurplusSource.DECLARED -> declaredYear(organisationId, input.yearEndDate)
            }
        val netSurplus =
            input.declaredNetSurplus ?: ledgerSurplus(organisationId, input.yearEndDate)
        return JudgedAppropriation(lines, netSurplus, year, currency)
    }

    /**
     * Refuses a second posted appropriation of the year, a statutory line below the pack's minimum
     * on the posting date (R4), and lines that take more than retained earnings holds (R9).
     * Returns the minimum it judged by. The refusals name no figure and no percentage.
     */
    fun requireRules(
        organisationId: UUID,
        input: AppropriationInput,
        judged: JudgedAppropriation,
    ): ReserveMinimum {
        if (appropriations
                .postedYearEnds(organisationId, input.yearEndDate, input.yearEndDate)
                .isNotEmpty()
        ) {
            throw alreadyAppropriated()
        }
        val required = minimum.on(organisationId, input.postingDate)
        val statutory =
            judged.lines
                .filter { it.kind == AppropriationLineKind.STATUTORY_RESERVE }
                .sumOf { it.amount }
        val least =
            AppropriationPolicy.minimumTransfer(
                judged.netSurplus,
                required.percent,
                fractionDigits(judged.functionalCurrencyCode),
            )
        if (statutory < least) {
            throw InvalidOperationException(
                code = PostingErrorCodes.RESERVE_TRANSFER_BELOW_MINIMUM,
                safeDetail =
                    "The transfer to the statutory reserve is below the minimum the regulatory " +
                        "pack sets (reserve_transfer_min_of_surplus).",
            )
        }
        requireWithinRetainedEarnings(organisationId, judged)
        return required
    }

    /**
     * What an appropriation that is not posted yet is measured against as things stand: the least
     * the statutory reserve must take of the surplus the ledger now holds, and what retained
     * earnings holds. A figure nobody can give now (no value in the pack, no designated account,
     * no business date) is null rather than a refusal, because this is a reading and submission
     * still refuses.
     */
    fun limitsOf(appropriation: SurplusAppropriation): AppropriationLimits {
        val currency = appropriation.functionalCurrencyCode
        val percent =
            orNull { minimum.on(appropriation.organisationId, appropriation.postingDate) }?.percent
        val netSurplus = orNull { surplusNow(appropriation) }
        return AppropriationLimits(
            minimumPercent = percent,
            minimumReserve =
                if (percent == null || netSurplus == null) {
                    null
                } else {
                    AppropriationPolicy.minimumTransfer(
                        netSurplus,
                        percent,
                        fractionDigits(currency),
                    )
                },
            retainedEarnings =
                orNull { retainedEarningsHeld(appropriation.organisationId, currency) },
        )
    }

    /** What submission would judge by: the ledger's figure may have moved since the last save. */
    private fun surplusNow(appropriation: SurplusAppropriation): BigDecimal =
        when (appropriation.surplusSource) {
            SurplusSource.LEDGER -> {
                ledgerSurplus(appropriation.organisationId, appropriation.yearEndDate)
            }

            SurplusSource.DECLARED -> {
                appropriation.netSurplus
            }
        }

    private fun <T> orNull(read: () -> T): T? =
        try {
            read()
        } catch (_: ApplicationException) {
            null
        }

    private fun judgeLines(
        organisationId: UUID,
        input: AppropriationInput,
        currency: String,
    ): List<AppropriationLine> {
        val named =
            accounts.findByIds(organisationId, input.named.map { it.accountId }.toSet())
        if (input.named.any { it.accountId !in named }) {
            throw ResourceNotFoundException(
                code = PostingErrorCodes.GL_ACCOUNT_NOT_FOUND,
                safeDetail = "No such account exists for this organisation.",
            )
        }
        val statutory =
            input.statutoryReserveAmount?.let { amount ->
                requireStatutoryAccount(organisationId) to amount
            }
        val requested =
            listOfNotNull(
                statutory?.let { (account, amount) ->
                    Triple(AppropriationLineKind.STATUTORY_RESERVE, account.id, amount)
                },
            ) +
                input.transfers.map {
                    Triple(AppropriationLineKind.RESERVE_TRANSFER, it.accountId, it.amount)
                } +
                listOf(
                    AppropriationLineKind.DIVIDEND to input.dividend,
                    AppropriationLineKind.DEPOSIT_INTEREST to input.depositInterest,
                ).mapNotNull { (kind, set) -> set?.let { Triple(kind, it.accountId, it.amount) } }
        val lines =
            requested.mapIndexed { index, (kind, accountId, amount) ->
                AppropriationLine(index + 1, kind, accountId, amount)
            }
        val involved =
            named + listOfNotNull(statutory?.first).associateBy { it.id }
        AppropriationPolicy.requireLines(lines, involved, currency, fractionDigits(currency))
        return lines
    }

    private fun requireStatutoryAccount(organisationId: UUID) =
        accounts.findDesignated(organisationId, GlAccountDesignation.STATUTORY_RESERVE)
            ?: throw ConflictException(
                code = PostingErrorCodes.STATUTORY_RESERVE_ACCOUNT_MISSING,
                safeDetail = "No account is designated as the statutory reserve.",
            )

    /** The year ending [yearEnd] must be one, with its final period closed; returns its id. */
    private fun closedYear(
        organisationId: UUID,
        yearEnd: LocalDate,
    ): UUID {
        val period = periods.findCovering(organisationId, yearEnd)
        val position = period?.let(years::positionOf)
        val closed =
            period != null &&
                position != null &&
                position.isFinalPeriod &&
                position.yearEnd == yearEnd &&
                period.status in CLOSED_STATUSES
        if (!closed) {
            throw ConflictException(
                code = PostingErrorCodes.APPROPRIATION_YEAR_NOT_CLOSED,
                safeDetail = "No closed fiscal year ends on $yearEnd.",
            )
        }
        return position.fiscalYearId
    }

    /**
     * A declared surplus is only for a year the ledger cannot answer for (B7). A date inside the
     * fiscal calendar must be the last day of a closed year, so one year is not appropriated twice
     * under two dates and its reopen guard holds. Only a date outside every calendar year has no
     * year's id, and it must be twelve months or more from every posted appropriation's year end.
     */
    private fun declaredYear(
        organisationId: UUID,
        yearEnd: LocalDate,
    ): UUID? {
        requireDeclarable(organisationId, yearEnd)
        calendar.findYearOverlapping(organisationId, yearEnd, yearEnd)?.let {
            return closedYear(organisationId, yearEnd)
        }
        requireNoPostedNeighbour(organisationId, yearEnd)
        return null
    }

    /**
     * No calendar says where a year before it starts, so a posted appropriation less than twelve
     * months away is taken to be of the same year. At approval, `SERIALIZABLE`, this read
     * conflicts with a concurrent approval that posts a neighbouring year end.
     */
    private fun requireNoPostedNeighbour(
        organisationId: UUID,
        yearEnd: LocalDate,
    ) {
        val overlaps =
            appropriations
                .postedYearEnds(organisationId, yearEnd.minusYears(1), yearEnd.plusYears(1))
                .any { AppropriationPolicy.lessThanAYearApart(it, yearEnd) }
        if (overlaps) {
            throw ConflictException(
                code = PostingErrorCodes.APPROPRIATION_DECLARED_YEAR_OVERLAPS,
                safeDetail =
                    "A posted appropriation has a year end less than twelve months from " +
                        "$yearEnd.",
            )
        }
    }

    /** On or before the posted opening's date, and with no close of the year in the ledger. */
    private fun requireDeclarable(
        organisationId: UUID,
        yearEnd: LocalDate,
    ) {
        val openingDate = postedOpeningDate(organisationId)
        if (openingDate == null || yearEnd.isAfter(openingDate)) {
            throw declaredNotAllowed(
                "A declared surplus is only for a year ending on or before the date of the " +
                    "posted opening balances.",
            )
        }
        if (surplus.of(organisationId, yearEnd) != null) {
            throw declaredNotAllowed(
                "The ledger holds the close of the year ending $yearEnd; take its surplus " +
                    "from the ledger.",
            )
        }
    }

    private fun declaredNotAllowed(detail: String) =
        InvalidOperationException(
            code = PostingErrorCodes.APPROPRIATION_DECLARED_SURPLUS_NOT_ALLOWED,
            safeDetail = detail,
        )

    /** What the close posted (R2), or nothing for a year after go-live that broke even (R3). */
    private fun ledgerSurplus(
        organisationId: UUID,
        yearEnd: LocalDate,
    ): BigDecimal {
        surplus.of(organisationId, yearEnd)?.let { return it }
        val openingDate = postedOpeningDate(organisationId)
        if (openingDate != null && !yearEnd.isAfter(openingDate)) {
            throw ConflictException(
                code = PostingErrorCodes.APPROPRIATION_SURPLUS_NOT_IN_LEDGER,
                safeDetail =
                    "The ledger holds no close of the year ending $yearEnd; declare its surplus.",
            )
        }
        return BigDecimal.ZERO
    }

    private fun postedOpeningDate(organisationId: UUID): LocalDate? =
        openings
            .list(organisationId, OpeningBatchStatus.POSTED, 0, 1)
            .firstOrNull()
            ?.openingDate

    private fun requireWithinRetainedEarnings(
        organisationId: UUID,
        judged: JudgedAppropriation,
    ) {
        val held = retainedEarningsHeld(organisationId, judged.functionalCurrencyCode)
        if (judged.lines.sumOf { it.amount } > held) {
            throw ConflictException(
                code = PostingErrorCodes.APPROPRIATION_EXCEEDS_RETAINED_EARNINGS,
                safeDetail = "The appropriation takes more than retained earnings holds.",
            )
        }
    }

    /** The retained-earnings credit balance at the business date, tenant-wide. */
    private fun retainedEarningsHeld(
        organisationId: UUID,
        currencyCode: String,
    ): BigDecimal {
        val retained =
            accounts.findDesignated(organisationId, GlAccountDesignation.RETAINED_EARNINGS)
                ?: throw ConflictException(
                    code = PostingErrorCodes.RETAINED_EARNINGS_ACCOUNT_MISSING,
                    safeDetail = "No account is designated as retained earnings.",
                )
        val businessDate =
            businessDates.currentBusinessDate(organisationId)?.businessDate
                ?: throw ConflictException(
                    code = PostingErrorCodes.BUSINESS_DATE_UNAVAILABLE,
                    safeDetail = "The organisation has no business date yet.",
                )
        // Signed debit positive, so the account's credit balance is the negation.
        return balances
            .balancesAsOf(organisationId, null, currencyCode, businessDate)
            .get(retained.id)
            ?.functional
            ?.negate()
            ?: BigDecimal.ZERO
    }

    private fun functionalCurrency(organisationId: UUID): String =
        tenants.functionalCurrencyOf(organisationId)
            ?: throw ConflictException(
                code = PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE,
                safeDetail = "The organisation has no functional currency.",
            )

    private fun fractionDigits(currency: String): Int =
        MoneyPolicy.requireCurrency(currency).defaultFractionDigits

    private companion object {
        val CLOSED_STATUSES = setOf(FiscalPeriodStatus.CLOSED, FiscalPeriodStatus.LOCKED)
    }
}
