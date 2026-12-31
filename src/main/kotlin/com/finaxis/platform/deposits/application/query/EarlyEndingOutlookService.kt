package com.finaxis.platform.deposits.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountReader
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.interest.EarnedInterestSettlement
import com.finaxis.platform.deposits.application.interest.InterestPayments
import com.finaxis.platform.deposits.application.product.DepositProductErrors
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.term.DepositTerm
import com.finaxis.platform.deposits.application.term.DepositTermErrors
import com.finaxis.platform.deposits.application.term.DepositTermStore
import com.finaxis.platform.deposits.application.term.forfeitedOn
import com.finaxis.platform.deposits.application.unseen
import com.finaxis.platform.deposits.domain.DepositAmounts
import com.finaxis.platform.deposits.domain.DepositTermStatus
import com.finaxis.platform.deposits.domain.FamilyPolicy
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * What ending [term] on [asOf] would come to. It promises nothing: the ending works it out again on
 * the day it is approved.
 */
data class EarlyEndingOutlook(
    val account: DepositAccount,
    val term: DepositTerm,
    val asOf: LocalDate,
    /** What the member earned so far and was not paid. */
    val interest: BigDecimal,
    /** The part of [interest] the member would give up. */
    val forfeited: BigDecimal,
    /** Null when the pack in force does not state it; the ending then refuses. */
    val taxPercent: BigDecimal?,
    /** The tax on the rest of the interest; null with [taxPercent]. */
    val withholdingTax: BigDecimal?,
    /** Whether the interest up to yesterday is not worked out yet; the ending then refuses. */
    val interestBehind: Boolean,
) {
    /** What the account would hold then, free to use; null with [taxPercent]. */
    val balanceAfter: BigDecimal? =
        withholdingTax?.let { account.ledgerBalance + interest - forfeited - it }

    override fun toString(): String = "EarlyEndingOutlook(term=${term.id}, asOf=$asOf)"
}

/** Tells what ending a term early costs before anybody asks. Nothing is locked or stored. */
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class EarlyEndingOutlookService(
    private val guard: DepositPermissionGuard,
    private val reader: DepositAccountReader,
    private val terms: DepositTermStore,
    private val tenants: DepositTenantLookup,
    private val payments: InterestPayments,
    private val settlement: EarnedInterestSettlement,
) {
    /** The outlook of the term that runs on [accountId], an account of [policy]'s family. */
    @GatedRead
    fun of(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
    ): EarlyEndingOutlook {
        val visibility =
            guard.branchVisibility(actor.actorId, actor.organisationId, policy.accountView)
        if (visibility.restriction?.isEmpty() == true) {
            throw MissingPermissionException(policy.accountView)
        }
        val scope = FamilyScope(actor.organisationId, policy.family)
        val account =
            reader.account(scope, accountId, visibility.restriction) ?: throw unseen(visibility)
        // A term starts only once the one before it ended, so one that runs is the newest.
        val term =
            terms
                .page(scope, accountId, page = 0, size = 1)
                .items
                .firstOrNull { it.status == DepositTermStatus.RUNNING }
                ?: conflict(DepositTermErrors.NOT_RUNNING, "The account has no term that runs.")
        val today =
            tenants.currentBusinessDate(actor.organisationId)
                ?: conflict(
                    DepositProductErrors.BUSINESS_DATE_MISSING,
                    "The organisation has no business date.",
                )
        val forfeited = term.forfeitedOn(account, today)
        val kept = DepositAmounts.postable(account.accruedInterest - forfeited, term.currencyCode)
        val taxPercent = payments.taxPercent(actor.organisationId, today)
        return EarlyEndingOutlook(
            account = account,
            term = term,
            asOf = today,
            interest = kept + forfeited,
            forfeited = forfeited,
            taxPercent = taxPercent,
            withholdingTax =
                taxPercent?.let { DepositAmounts.percentOf(kept, it, term.currencyCode) },
            interestBehind = settlement.isBehind(account, today),
        )
    }
}
