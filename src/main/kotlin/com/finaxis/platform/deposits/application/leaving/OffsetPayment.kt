package com.finaxis.platform.deposits.application.leaving

import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.deposits.DepositOffsetDivision
import com.finaxis.platform.deposits.DepositOffsetRequest
import com.finaxis.platform.deposits.application.account.DecidedMovement
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountErrors
import com.finaxis.platform.deposits.application.account.DepositHold
import com.finaxis.platform.deposits.application.account.DepositHoldStore
import com.finaxis.platform.deposits.application.account.DepositRemovals
import com.finaxis.platform.deposits.application.account.PaidLoan
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.invalid
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositAmounts
import com.finaxis.platform.deposits.domain.DepositHoldKind
import com.finaxis.platform.deposits.domain.DepositHoldStatus
import com.finaxis.platform.deposits.domain.DepositMovementType
import com.finaxis.platform.deposits.domain.DepositReferences
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * What an offset may take from an account, and the taking (#600). What the member pledged for the
 * very loan that is paid counts as free, and is freed as the offset takes it; what is held for
 * anything else stays.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class OffsetPayment(
    private val holds: DepositHoldStore,
    private val removals: DepositRemovals,
    private val regulations: RegulatoryPolicy,
) {
    /** Requires that [request] names the loan, an amount and a notice already given. */
    fun requireStated(
        request: DepositOffsetRequest,
        account: DepositAccount,
        today: LocalDate,
    ) {
        val loanNamed =
            request.obligationReference.isNotBlank() &&
                request.obligationReference.length <= MAX_REFERENCE
        val payable =
            request.amount.signum() > 0 &&
                DepositAmounts.fits(request.amount, account.currencyCode)
        if (!loanNamed || !payable || request.noticeGivenOn.isAfter(today)) {
            invalid(
                LeavingErrors.OFFSET_INVALID,
                "An offset names the loan in 1 to $MAX_REFERENCE characters, a positive amount " +
                    "of the currency and a notice given by the business date.",
            )
        }
    }

    /** Requires that the locked [account] can pay [amount] of the loan [pledgeReference] backs. */
    fun requirePayable(
        account: DepositAccount,
        pledgeReference: String,
        amount: BigDecimal,
    ) {
        if (account.status !in PAYING) {
            conflict(
                LeavingErrors.OFFSET_ACCOUNT_NOT_READY,
                "The account is frozen or closed.",
            )
        }
        if (account.termRunning) {
            conflict(
                DepositAccountErrors.TERM_RUNNING,
                "The term of the account runs; end it first.",
            )
        }
        val free = account.available + pledged(account, pledgeReference).sumOf { it.amount }
        if (amount > free) {
            conflict(
                DepositAccountErrors.BALANCE_INSUFFICIENT,
                "The account does not have that much available for this loan.",
            )
        }
    }

    /** Pays the loan of [offset] as [division] says; one posting for each part above zero. */
    fun pay(
        offset: DepositOffset,
        division: DepositOffsetDivision,
        today: LocalDate,
        actorId: UUID,
    ): List<PostingReceipt> {
        requireNoticeServed(offset, today)
        requireDivided(offset, division)
        val account =
            checkNotNull(holds.lockAccount(offset.organisationId, offset.depositAccountId))
        val pledgeReference = division.pledgeReference ?: offset.obligationReference
        requirePayable(account, pledgeReference, offset.amount)
        val freed =
            if (division.pledgeReference == null) {
                offset.amount
            } else {
                (offset.amount - account.available).max(BigDecimal.ZERO)
            }
        free(account, pledgeReference, freed, actorId)
        val events = FamilyPolicy.of(account.family).offsetEvents
        return division.parts().filterValues { it.signum() > 0 }.map { (part, amount) ->
            removals.payLoan(
                account,
                DecidedMovement(
                    type = DepositMovementType.OFFSET,
                    event = events.getValue(part),
                    amount = amount,
                    reference = DepositReferences.offset(offset.id, part),
                    today = today,
                    actorId = actorId,
                ),
                PaidLoan(offset.obligationReference, division.loanBranchId),
            )
        }
    }

    private fun requireNoticeServed(
        offset: DepositOffset,
        today: LocalDate,
    ) {
        val days =
            regulations
                .forTenant(
                    offset.organisationId,
                    today,
                ).deposits
                .depositOffsetNoticeDays()
        if (offset.noticeGivenOn.plusDays(days).isAfter(today)) {
            conflict(
                LeavingErrors.OFFSET_NOTICE_RUNNING,
                "The member's notice of the offset has not run out.",
            )
        }
    }

    private fun requireDivided(
        offset: DepositOffset,
        division: DepositOffsetDivision,
    ) {
        val parts = division.parts().values
        val fits =
            parts.all { it.signum() >= 0 && DepositAmounts.fits(it, offset.currencyCode) } &&
                parts.sumOf { it }.compareTo(offset.amount) == 0
        if (!fits) {
            invalid(
                LeavingErrors.OFFSET_INVALID,
                "The parts of the loan must add up to the amount of the offset.",
            )
        }
    }

    /** Lowers what is pledged for the loan by [amount]. */
    private fun free(
        account: DepositAccount,
        pledgeReference: String,
        amount: BigDecimal,
        actorId: UUID,
    ) {
        var left = amount
        pledged(account, pledgeReference).forEach { hold ->
            val freed = left.min(hold.amount)
            left -= freed
            if (freed.compareTo(hold.amount) == 0) {
                holds.end(account, hold, DepositHoldStatus.OFFSET, actorId)
            } else if (freed.signum() > 0) {
                holds.lower(account, hold, hold.amount - freed, actorId)
            }
        }
    }

    private fun pledged(
        account: DepositAccount,
        pledgeReference: String,
    ): List<DepositHold> =
        PLEDGES
            .mapNotNull { holds.activePledge(account.organisationId, it, pledgeReference) }
            .filter { it.depositAccountId == account.id }

    private companion object {
        const val MAX_REFERENCE = 200
        val PAYING = setOf(DepositAccountStatus.OPEN, DepositAccountStatus.DORMANT)
        val PLEDGES = listOf(DepositHoldKind.LOAN_COLLATERAL, DepositHoldKind.GUARANTEE_LIEN)
    }
}
