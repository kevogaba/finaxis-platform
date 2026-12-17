package com.finaxis.platform.accounting.application.yearend

import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.FiscalYearPosition
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.ledger.LedgerPostingRequest
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.ResolvedLegs
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.FiscalPeriodSnapshot
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import org.springframework.stereotype.Component
import java.util.UUID

/** One closing journal the year-end close posted. */
data class ClosingJournal(
    val branchId: UUID?,
    val journalEntryId: UUID,
    val accountsCleared: Int,
)

/**
 * Posts the year-end closing journals (ADR 0059 decisions 2 to 4): one functional-currency
 * `CLOSING` journal per branch scope holding an income or expense balance at the year's end,
 * dated that day, clearing each account on the opposite side and balancing on the tenant's
 * retained-earnings account.
 *
 * **The one door through which a `CLOSING` journal enters the engine, and one caller:**
 * `FiscalPeriodLifecycleService`'s close of a year's final period, under that period's exclusive
 * lock and inside the `SERIALIZABLE` transaction the close route opened (`YearEndCloseRuleTests`
 * keeps it to that caller). The engine waives, for the entry type alone, the backdate break-glass,
 * the session-branch match and branch postability; the authority is `fiscal_period.close` plus the
 * readiness policy, which has already run.
 *
 * Each journal zeroes the balance *as it then stands*, so a re-close after a reopen posts only the
 * difference, and nothing when nothing moved. The source reference counts the period's closes, so
 * a re-close is a new posting and not a replay of the first.
 */
@Component
class YearEndCloseService(
    private val planner: YearEndClosePlanner,
    private val engine: PostingEngine,
    private val accounts: GlAccountStore,
    private val tenants: AccountingTenantLookup,
) {
    /**
     * Posts the closing journals of [period], the final period of the year [year], as [actorId].
     * Returns what it posted, in branch order (head office first); empty when nothing needs
     * clearing.
     */
    fun post(
        period: FiscalPeriodSnapshot,
        year: FiscalYearPosition,
        actorId: UUID,
    ): List<ClosingJournal> {
        val organisationId = period.key.organisationId
        val functional =
            tenants.functionalCurrencyOf(organisationId)
                ?: throw InvalidOperationException(
                    code = PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE,
                    safeDetail = "The organisation has no functional currency.",
                )
        val plan = planner.plan(organisationId, year.yearEnd, functional)
        if (plan.scopes.isEmpty()) {
            return emptyList()
        }
        val retained = retainedEarnings(organisationId)
        plan.scopes.forEach { requireWithinBound(it) }
        return plan.scopes.map { scope ->
            ClosingJournal(
                scope.branchId,
                postScope(CloseRun(organisationId, actorId, year, retained, functional), scope),
                scope.lines.size,
            )
        }
    }

    /** The `ACTIVE` retained-earnings account, or the refusal naming its absence. */
    fun retainedEarnings(organisationId: UUID): UUID =
        accounts
            .findDesignated(organisationId, GlAccountDesignation.RETAINED_EARNINGS)
            ?.takeIf { it.status == GlAccountStatus.ACTIVE }
            ?.id
            ?: throw ConflictException(
                code = PostingErrorCodes.RETAINED_EARNINGS_ACCOUNT_MISSING,
                safeDetail =
                    "The organisation has no active retained-earnings account designated; " +
                        "designate one before closing a fiscal year.",
            )

    private fun requireWithinBound(scope: ScopeClosePlan) {
        if (scope.lines.size > MAX_ACCOUNTS_PER_SCOPE) {
            throw ConflictException(
                code = PostingErrorCodes.YEAR_END_CLOSE_SCOPE_TOO_LARGE,
                safeDetail =
                    "The year-end close of one branch scope would clear ${scope.lines.size} " +
                        "accounts, more than the $MAX_ACCOUNTS_PER_SCOPE one journal may hold.",
            )
        }
    }

    /** What one close shares across its branch scopes. */
    private class CloseRun(
        val organisationId: UUID,
        val actorId: UUID,
        val year: FiscalYearPosition,
        val retainedEarningsAccountId: UUID,
        val functional: String,
    )

    private fun postScope(
        run: CloseRun,
        scope: ScopeClosePlan,
    ): UUID {
        val (organisationId, actorId, year) = Triple(run.organisationId, run.actorId, run.year)
        val branchKey = scope.branchId?.toString() ?: HEAD_OFFICE
        val reference = "fiscal-year-close:${year.fiscalYearId}:$branchKey:${year.priorCloses + 1}"
        return engine
            .post(
                LedgerPostingRequest(
                    context = AccountingContext(organisationId, scope.branchId, actorId),
                    source =
                        AccountingSourceReference(
                            AccountingSourceReference.ACCOUNTING_MODULE,
                            SOURCE_TYPE,
                            year.fiscalYearId,
                            reference,
                        ),
                    eventCode = EVENT_CODE,
                    entryType = JournalEntryType.CLOSING,
                    dates =
                        PostingDateRequest(
                            transactionDate = year.yearEnd,
                            valueDate = year.yearEnd,
                            postingDate = year.yearEnd,
                        ),
                    narrative = "Year-end close as of ${year.yearEnd}",
                ),
            ) {
                ResolvedLegs(
                    legsOf(scope, run.retainedEarningsAccountId, run.functional),
                    null,
                )
            }.journalEntryId
    }

    private fun legsOf(
        scope: ScopeClosePlan,
        retainedEarningsAccountId: UUID,
        functional: String,
    ): List<PostingLeg> {
        val clearing =
            scope.lines.map {
                PostingLeg(
                    accountId = it.accountId,
                    side = it.side,
                    amount = MonetaryAmount(it.signedBalance.abs(), functional),
                )
            }
        val side = scope.retainedEarningsSide ?: return clearing
        return clearing +
            PostingLeg(
                accountId = retainedEarningsAccountId,
                side = side,
                amount = MonetaryAmount(scope.netEarnings.abs(), functional),
            )
    }

    private companion object {
        /**
         * The accounts one journal may clear: a tenant holds 500 to 2,000 accounts by design (the
         * reporting reads' own bound), so a journal of every one of them plus the retained-earnings
         * line is the largest the close is asked to post until the engine's limit is measured (ADR
         * 0059 owner question 5, option A).
         */
        const val MAX_ACCOUNTS_PER_SCOPE = 2_000
        const val SOURCE_TYPE = "FISCAL_YEAR_CLOSE"
        const val EVENT_CODE = "FISCAL_YEAR_CLOSE"
        const val HEAD_OFFICE = "head-office"
    }
}
