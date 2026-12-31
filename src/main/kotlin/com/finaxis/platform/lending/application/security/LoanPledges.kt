package com.finaxis.platform.lending.application.security

import com.finaxis.platform.deposits.DepositHolds
import com.finaxis.platform.deposits.DepositPledge
import com.finaxis.platform.deposits.DepositPosition
import com.finaxis.platform.deposits.DepositPositions
import com.finaxis.platform.deposits.PledgeKind
import com.finaxis.platform.lending.LoanSecurity
import com.finaxis.platform.lending.SecurityAsk
import com.finaxis.platform.lending.SecurityKind
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanAccountStore
import com.finaxis.platform.lending.application.applications.LoanApplication
import com.finaxis.platform.lending.domain.LoanAmounts
import com.finaxis.platform.member.MemberStandingStatus
import com.finaxis.platform.member.MemberStandings
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID

/** A borrower's own loan as their deposits are pledged for it. */
data class PledgedLoan(
    val organisationId: UUID,
    val memberId: UUID,
    /** The application, from the acceptance on; the loan itself when it never had one. */
    val key: UUID,
    val currencyCode: String,
) {
    /** What the pledge of the account [depositAccountId] is known by; each has its own (N11). */
    fun referenceOn(depositAccountId: UUID): String = "$key:$depositAccountId"

    /** How a loan and its application share their pledges. */
    companion object {
        /** The pledges of [application]. */
        fun of(application: LoanApplication): PledgedLoan =
            PledgedLoan(
                application.organisationId,
                application.memberId,
                application.id,
                application.currencyCode,
            )

        /** The pledges of [loan]. */
        fun of(loan: LoanAccount): PledgedLoan =
            PledgedLoan(
                loan.organisationId,
                loan.memberId,
                loan.applicationId ?: loan.id,
                loan.currencyCode,
            )
    }
}

/**
 * The borrower's own deposits as security of their loan (#613, ADR 0069 N11), kept by `deposits`:
 * non-withdrawable deposits first, then savings, the oldest account first. Every method joins the
 * caller's transaction, in which the member is held, and checks no permission.
 */
@Component
class LoanPledges(
    private val positions: DepositPositions,
    private val holds: DepositHolds,
    private val standings: MemberStandings,
) {
    /** What is pledged for [loan]. */
    fun pledgedFor(loan: PledgedLoan): BigDecimal = accounts(loan).sumOf { it.pledged }

    /** What could be pledged for [loan], with what is pledged for it already. */
    fun reachable(loan: PledgedLoan): BigDecimal = accounts(loan).sumOf { it.pledged + it.free }

    /**
     * Pledges as much more as brings [loan] to [amount], as far as the open accounts have it.
     * Returns what is still missing, which is zero when all of it is pledged.
     */
    fun raiseTo(
        loan: PledgedLoan,
        amount: BigDecimal,
        actorId: UUID,
    ): BigDecimal {
        val before = accounts(loan)
        if (before.sumOf { it.pledged } >= amount) return BigDecimal.ZERO
        val accounts = locked(loan, before)
        var missing = (amount - accounts.sumOf { it.pledged }).max(BigDecimal.ZERO)
        if (missing.signum() == 0 || !mayPledge(loan)) return missing
        val pledges =
            accounts.mapNotNull { account ->
                val more = missing.min(account.free)
                missing -= more
                (account.pledged + more).takeIf { more.signum() > 0 }?.let { account to it }
            }
        // A pledge is never raised: the larger one takes the place of the one there is.
        pledges
            .map { it.first }
            .filter { it.pledged.signum() > 0 }
            .forEach { lower(loan, it, BigDecimal.ZERO, actorId) }
        if (pledges.isNotEmpty()) {
            holds.place(
                loan.organisationId,
                actorId,
                pledges.map { (account, pledged) ->
                    DepositPledge(
                        account.id,
                        PledgeKind.LOAN_COLLATERAL,
                        loan.referenceOn(account.id),
                        pledged,
                    )
                },
            )
        }
        return missing
    }

    /** Frees what is pledged for [loan] above [amount], from the account pledged last first. */
    fun lowerTo(
        loan: PledgedLoan,
        amount: BigDecimal,
        actorId: UUID,
    ) {
        val before = accounts(loan).filter { it.pledged.signum() > 0 }
        if (before.sumOf { it.pledged } <= amount) return
        val pledged = locked(loan, before).filter { it.pledged.signum() > 0 }
        var above = pledged.sumOf { it.pledged } - amount
        pledged.reversed().forEach {
            val freed = above.min(it.pledged)
            if (freed.signum() > 0) {
                lower(loan, it, it.pledged - freed, actorId)
                above -= freed
            }
        }
    }

    /** Locks what is pledged for [loan] and [paying], before that account pays the loan. */
    fun lockWith(
        loan: PledgedLoan,
        paying: UUID,
    ) {
        val pledged = accounts(loan).filter { it.pledged.signum() > 0 }.map { it.id }
        holds.lockAccounts(loan.organisationId, pledged.toSet() + paying)
    }

    /** [accounts] locked in the one order of `deposits`, and all of them read again. */
    private fun locked(
        loan: PledgedLoan,
        accounts: List<PledgeableAccount>,
    ): List<PledgeableAccount> {
        holds.lockAccounts(loan.organisationId, accounts.map { it.id }.toSet())
        return accounts(loan)
    }

    private fun lower(
        loan: PledgedLoan,
        account: PledgeableAccount,
        remaining: BigDecimal,
        actorId: UUID,
    ) = holds.lower(
        loan.organisationId,
        actorId,
        PledgeKind.LOAN_COLLATERAL,
        loan.referenceOn(account.id),
        remaining,
    )

    /** Nothing more is pledged of a member who is leaving. */
    private fun mayPledge(loan: PledgedLoan): Boolean =
        standings.of(loan.organisationId, loan.memberId)?.status in STAYING

    private fun accounts(loan: PledgedLoan): List<PledgeableAccount> {
        val held = positions.of(loan.organisationId, loan.memberId)
        return (held.bosa + held.savings)
            .filter { it.currencyCode == loan.currencyCode }
            .map { PledgeableAccount(it.depositAccountId, it.pledgedFor(loan), it.free()) }
    }

    private fun DepositPosition.pledgedFor(loan: PledgedLoan): BigDecimal {
        val reference = loan.referenceOn(depositAccountId)
        return pledges
            .filter { it.kind == PledgeKind.LOAN_COLLATERAL && it.obligationReference == reference }
            .sumOf { it.amount }
    }

    private fun DepositPosition.free(): BigDecimal = if (open) available else BigDecimal.ZERO

    private class PledgeableAccount(
        val id: UUID,
        val pledged: BigDecimal,
        val free: BigDecimal,
    )

    /** How much security a loan needs. */
    companion object {
        private const val PERCENT_DIGITS = 2
        private val STAYING =
            setOf(
                MemberStandingStatus.ACTIVE,
                MemberStandingStatus.DORMANT,
                MemberStandingStatus.SUSPENDED,
            )

        /** [coverPercent] of [principal], rounded up to the minor unit of [currencyCode]. */
        fun coverOf(
            principal: BigDecimal,
            coverPercent: BigDecimal,
            currencyCode: String,
        ): BigDecimal =
            (principal * coverPercent)
                .movePointLeft(PERCENT_DIGITS)
                .setScale(LoanAmounts.decimalsOf(currencyCode), RoundingMode.UP)
    }
}

/** Answers for the member's own deposits: what they could pledge covers what is asked. */
@Component
class DepositLoanSecurity(
    private val pledges: LoanPledges,
    private val loans: LoanAccountStore,
) : LoanSecurity {
    override val kind = SecurityKind.DEPOSITS

    override fun missing(ask: SecurityAsk): Set<String> {
        val loan =
            PledgedLoan(ask.organisationId, ask.memberId, ask.applicationId, ask.currencyCode)
        val freed =
            ask.replacedLoanId
                ?.let { loans.find(ask.organisationId, it) }
                ?.let { pledges.pledgedFor(PledgedLoan.of(it)) }
                ?: BigDecimal.ZERO
        val reachable = pledges.reachable(loan) + freed
        return if (reachable < ask.amount) setOf(DEPOSITS_TOO_LOW) else emptySet()
    }

    private companion object {
        const val DEPOSITS_TOO_LOW = "DEPOSITS_TOO_LOW"
    }
}
