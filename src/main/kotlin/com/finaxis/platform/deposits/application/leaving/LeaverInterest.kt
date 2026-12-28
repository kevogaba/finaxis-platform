package com.finaxis.platform.deposits.application.leaving

import com.finaxis.platform.deposits.application.account.DecidedMovement
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositRemovals
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.declaration.DeclaredAmount
import com.finaxis.platform.deposits.application.declaration.DeclaredInterestPayments
import com.finaxis.platform.deposits.application.declaration.DeclaredInterestPosting
import com.finaxis.platform.deposits.application.declaration.DeclaredPostingContext
import com.finaxis.platform.deposits.application.declaration.InterestDeclaration
import com.finaxis.platform.deposits.application.declaration.InterestDeclarationMapping
import com.finaxis.platform.deposits.application.interest.EarnedInterestSettlement
import com.finaxis.platform.deposits.application.interest.InterestPayments
import com.finaxis.platform.deposits.application.term.DepositTermErrors
import com.finaxis.platform.deposits.domain.DepositAmounts
import com.finaxis.platform.deposits.domain.DepositMovementType
import com.finaxis.platform.deposits.domain.DepositPostingEvent
import com.finaxis.platform.deposits.domain.DepositReferences
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.LeavingAmounts
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Says why the interest of a member who leaves cannot be worked out or paid yet. */
@Component
class LeaverInterestGaps(
    private val deposits: LeavingDeposits,
    private val earned: EarnedInterestSettlement,
    private val payments: InterestPayments,
) {
    /** What is missing to pay [account] all its interest on [today]; empty when nothing is. */
    fun of(
        account: DepositAccount,
        today: LocalDate,
    ): Set<String> {
        val taxed = isTaxed(account, today)
        val daily = !FamilyPolicy.of(account.family).declaresInterest
        return setOfNotNull(
            INTEREST_BEHIND.takeIf { daily && earned.isBehind(account, today) },
            RATE_MISSING.takeIf { taxed == null },
            TAX_MISSING.takeIf {
                taxed == true && payments.taxPercent(account.organisationId, today) == null
            },
        )
    }

    /** Whether tax is to be withheld from [account]; null while no rate says what it earned. */
    private fun isTaxed(
        account: DepositAccount,
        today: LocalDate,
    ): Boolean? =
        when {
            !FamilyPolicy.of(account.family).declaresInterest -> {
                account.accruedInterest >= DepositAmounts.minorUnit(account.currencyCode)
            }

            deposits.sharesOwed(account).any { it.untaxed } -> {
                true
            }

            else -> {
                earnsInterim(account, today)
            }
        }

    /** Whether [account] earned since the last declared year; null while no rate says so. */
    private fun earnsInterim(
        account: DepositAccount,
        today: LocalDate,
    ): Boolean? {
        val days = deposits.balanceDays(account, today)
        if (days.signum() <= 0) return false
        val rate = deposits.interimRate(account, today)?.terms?.ratePercent
        return rate?.let { LeavingAmounts.interim(days, it, account.currencyCode).signum() > 0 }
    }

    /** Why an exit waits for interest. */
    companion object {
        /** The daily interest up to yesterday is not worked out yet. */
        const val INTEREST_BEHIND = "deposit_interest_not_ready"

        /** No interim rate is approved. */
        const val RATE_MISSING = "deposit_interest_rate_missing"

        /** The regulatory pack states no tax on interest. */
        const val TAX_MISSING = "deposit_interest_tax_missing"
    }
}

/**
 * Adds the yearly kind of interest to an account before it closes (#600, ADR 0068 N6): every
 * declared share it is still owed, and at the interim rate what it earned since the last declared
 * year. All of it goes into the account, whichever way the member had chosen, because the refund
 * takes it out again.
 *
 * Locks: each declaration, then its share and the account.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class LeaverInterest(
    private val deposits: LeavingDeposits,
    private val payments: InterestPayments,
    private val declared: DeclaredInterestPayments,
    private val mapping: InterestDeclarationMapping,
    private val ledger: DeclaredInterestPosting,
    private val removals: DepositRemovals,
) {
    /** Pays the shares of declared years that [account] is owed, into it. */
    fun addDeclared(
        account: DepositAccount,
        today: LocalDate,
        actorId: UUID,
    ) {
        deposits.sharesOwed(account).forEach { share ->
            val percent = if (share.untaxed) tax(account, today) else BigDecimal.ZERO
            declared.payLeaver(account.organisationId, share, percent, today, actorId)
        }
    }

    /** Adds what the locked [account] earned since at the interim rate, less the tax. */
    fun addInterim(
        account: DepositAccount,
        today: LocalDate,
        actorId: UUID,
    ) {
        val days = deposits.balanceDays(account, today)
        if (days.signum() <= 0) return
        val interim =
            deposits.interimRate(account, today)
                ?: conflict(
                    LeavingErrors.INTERIM_RATE_MISSING,
                    "No interim rate is approved for members who leave.",
                )
        val gross =
            LeavingAmounts.interim(days, interim.terms.ratePercent, account.currencyCode)
        if (gross.signum() <= 0) return
        pay(account, interim, gross, today, actorId)
    }

    private fun pay(
        account: DepositAccount,
        interim: InterestDeclaration,
        gross: BigDecimal,
        today: LocalDate,
        actorId: UUID,
    ) {
        val percent = tax(account, today)
        val withheld = DepositAmounts.percentOf(gross, percent, account.currencyCode)
        val context =
            DeclaredPostingContext(interim, mapping.toLeave(interim, withheld, today), actorId)

        fun post(
            event: DepositPostingEvent,
            amount: BigDecimal,
        ) = ledger.paid(
            context,
            DeclaredAmount(event, account.branchId, amount, account.id.toString()),
        )
        post(DepositPostingEvent.BOSA_INTEREST_ACCRUED, gross)
        if (withheld.signum() > 0) post(DepositPostingEvent.BOSA_INTEREST_TAX, withheld)
        val net = gross - withheld
        if (net.signum() <= 0) return
        removals.putBack(
            account,
            DecidedMovement(
                type = DepositMovementType.INTEREST,
                event = DepositPostingEvent.BOSA_INTEREST_PAID,
                amount = net,
                reference = DepositReferences.leaverInterest(account.id),
                today = today,
                actorId = actorId,
            ),
        )
    }

    private fun tax(
        account: DepositAccount,
        today: LocalDate,
    ): BigDecimal =
        payments.taxPercent(account.organisationId, today)
            ?: conflict(
                DepositTermErrors.TAX_NOT_STATED,
                "The regulatory pack states no withholding tax on interest.",
            )
}
