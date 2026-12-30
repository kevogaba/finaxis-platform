package com.finaxis.platform.deposits.application.term

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.EarlyTermEnding
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.interest.EarnedInterestSettlement
import com.finaxis.platform.deposits.application.product.DepositProductErrors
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
class TermEndings(
    private val terms: DepositTermStore,
    private val interest: EarnedInterestSettlement,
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
        interest.requireWorkedOut(account, today)
        val isOver = term.maturesOn?.let { it <= today } == true
        val forfeited =
            if (keepsAll || isOver) BigDecimal.ZERO else forfeited(account, term, today)
        interest.settle(account, term.id, today, actorId, forfeited)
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

    private companion object {
        val HUNDRED = BigDecimal(100)
    }
}
