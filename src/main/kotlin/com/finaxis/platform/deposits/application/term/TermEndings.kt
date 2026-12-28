package com.finaxis.platform.deposits.application.term

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountErrors
import com.finaxis.platform.deposits.application.account.EarlyTermEnding
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.interest.InterestPayments
import com.finaxis.platform.deposits.application.interest.InterestPayout
import com.finaxis.platform.deposits.application.interest.InterestRunStore
import com.finaxis.platform.deposits.application.product.DepositProductErrors
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositAmounts
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.DepositTermStatus
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * Ends a term before its day (#596, O6): the member keeps the part of its interest the product
 * stated when it was placed, and never loses principal. What they keep is added to the account,
 * where the money stays free.
 */
@Component
@Suppress("LongParameterList") // What an ending reads, pays and records.
class TermEndings(
    private val terms: DepositTermStore,
    private val runs: InterestRunStore,
    private val versions: DepositProductVersionStore,
    private val payments: InterestPayments,
    private val tenants: DepositTenantLookup,
    private val auditService: AuditService,
) : EarlyTermEnding {
    @Transactional(propagation = Propagation.MANDATORY)
    override fun end(
        account: DepositAccount,
        actorId: UUID,
    ) {
        endEarly(account, actorId)
    }

    /** Ends the term of [account], which the caller holds; [keepsAll] gives up no interest. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun endEarly(
        account: DepositAccount,
        actorId: UUID,
        keepsAll: Boolean = false,
    ): DepositTerm {
        val term =
            terms.running(account)
                ?: conflict(DepositTermErrors.NOT_RUNNING, "The account has no term that runs.")
        val today =
            tenants.lockCurrentBusinessDate(account.organisationId)
                ?: conflict(
                    DepositProductErrors.BUSINESS_DATE_MISSING,
                    "The organisation has no business date.",
                )
        if (runs.nextDay(account.interestScope())?.isBefore(today) == true) {
            conflict(
                DepositTermErrors.INTEREST_BEHIND,
                "The interest up to yesterday is not worked out yet; try again shortly.",
            )
        }
        val isOver = term.maturesOn?.let { it <= today } == true
        val forfeited =
            if (keepsAll || isOver) BigDecimal.ZERO else forfeited(account, term, today)
        pay(account, term, today, forfeited, actorId)
        val ended =
            terms.end(term, TermEnding(DepositTermStatus.ENDED_EARLY, today, forfeited), actorId)
        auditService.record(
            DepositAuditCommands.term(DepositAuditActions.TERM_END, actorId, account, ended),
        )
        return ended
    }

    /** In whole minor units, for the member's good, and never more than what is still owed. */
    private fun forfeited(
        account: DepositAccount,
        term: DepositTerm,
        today: LocalDate,
    ): BigDecimal {
        val earned = term.earning().between(term.placedOn, today.minusDays(1))
        val lost = earned * (HUNDRED - term.earlyInterestPercent).movePointLeft(2)
        return DepositAmounts.postable(
            lost.min(account.accruedInterest),
            account.currencyCode,
        )
    }

    private fun pay(
        account: DepositAccount,
        term: DepositTerm,
        today: LocalDate,
        forfeited: BigDecimal,
        actorId: UUID,
    ) {
        if (account.accruedInterest < DepositAmounts.minorUnit(account.currencyCode)) return
        val taxPercent =
            payments.taxPercent(account.organisationId, today)
                ?: conflict(
                    DepositTermErrors.TAX_NOT_STATED,
                    "The regulatory pack states no withholding tax on interest.",
                )
        val version =
            versions.inForce(
                FamilyScope(account.organisationId, account.family),
                account.depositProductId,
                today,
            ) ?: conflict(
                DepositAccountErrors.PRODUCT_NOT_IN_FORCE,
                "No approved terms of the product are in force.",
            )
        val run =
            runs.newestFinished(account.interestScope())
                ?: conflict(
                    DepositTermErrors.INTEREST_BEHIND,
                    "The interest of the account has not been worked out yet.",
                )
        payments.payTerm(
            InterestPayout(run, version.terms.mappingSetId, term.id, today, actorId),
            account,
            taxPercent,
            forfeited,
        )
    }

    private companion object {
        val HUNDRED = BigDecimal(100)
    }
}
