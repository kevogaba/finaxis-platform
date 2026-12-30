package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.common.payments.PayoutDispatcher
import com.finaxis.platform.common.payments.PayoutRequest
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.invalid
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositReferences
import com.finaxis.platform.deposits.domain.DepositTerms
import com.finaxis.platform.deposits.domain.FamilyPolicy
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Savings to pay out now. */
data class WithdrawalOrder(
    val withdrawalId: UUID,
    val actorId: UUID,
    val account: DepositAccount,
    /** The account's member, held. */
    val member: LockedDepositor,
    val amount: BigDecimal,
    /** Null for the way the member prefers. */
    val channel: PayoutChannel?,
    val signedBy: Set<UUID>,
) {
    override fun toString(): String = "WithdrawalOrder(withdrawalId=$withdrawalId)"
}

/**
 * Takes savings out of an account and has the member paid, together or not at all (#595, ADR 0068
 * N8). The caller has authorised the act; what the account itself refuses is the movement's to say.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class WithdrawalPayments(
    private val versions: DepositProductVersionStore,
    private val withdrawals: WithdrawalStore,
    private val clearing: DepositClearing,
    private val movements: DepositMovementService,
    private val payouts: PayoutDispatcher,
) {
    /** Pays [order] out. */
    fun pay(order: WithdrawalOrder): WithdrawalPayment {
        val account = order.account
        requireMember(order)
        val terms = requireProduct(account, order.member.businessDate)
        val movement =
            movements.withdraw(
                WithdrawDepositCommand(
                    organisationId = account.organisationId,
                    actorId = order.actorId,
                    withdrawalId = order.withdrawalId,
                    accountId = account.id,
                    amount = order.amount,
                    today = order.member.businessDate,
                    signedBy = order.signedBy,
                ),
            )
        val ticket =
            payouts.dispatch(
                PayoutRequest(
                    organisationId = account.organisationId,
                    actorId = order.actorId,
                    sourceModule = DepositLedgerPosting.SOURCE_MODULE,
                    sourceReference = DepositReferences.withdrawal(order.withdrawalId),
                    memberId = account.memberId,
                    branchId = account.branchId,
                    amount = order.amount,
                    currencyCode = account.currencyCode,
                    channel = order.channel,
                    sourceJournalId = movement.journalEntryId,
                    // At the counter the teller's own limit decides (O8).
                    tellerDecides = true,
                ),
            )
        terms.charges?.withdrawal?.let { charge ->
            movements.charge(
                ChargeDepositCommand(
                    organisationId = account.organisationId,
                    actorId = order.actorId,
                    accountId = account.id,
                    charge = charge,
                    reference = DepositReferences.withdrawalCharge(order.withdrawalId),
                    mappingSetId = terms.mappingSetId,
                ),
            )
        }
        return WithdrawalPayment(movement.id, ticket.payoutId, ticket.channel, order.signedBy)
    }

    private fun requireMember(order: WithdrawalOrder) {
        if (!order.member.mayTakeOut) {
            conflict(
                DepositAccountErrors.MEMBER_RESTRICTED,
                "The member may not take money out as they stand.",
            )
        }
        if (!order.member.isSignedBy(order.signedBy)) {
            invalid(
                DepositAccountErrors.SIGNATORIES_INSUFFICIENT,
                "The signatories named do not satisfy the member's mandate.",
            )
        }
    }

    /** Requires a withdrawal left this month and that payouts find the money; answers the terms. */
    private fun requireProduct(
        account: DepositAccount,
        today: LocalDate,
    ): DepositTerms {
        val version =
            versions.inForce(
                FamilyScope(account.organisationId, account.family),
                account.depositProductId,
                today,
            ) ?: conflict(
                DepositAccountErrors.PRODUCT_NOT_IN_FORCE,
                "No approved terms of the product are in force.",
            )
        val limit = version.terms.withdrawalLimitCount
        if (limit != null && withdrawals.countInMonthOf(account, today) >= limit) {
            conflict(
                DepositAccountErrors.WITHDRAWAL_LIMIT_REACHED,
                "The product allows no more withdrawals this month.",
            )
        }
        val event = FamilyPolicy.of(account.family).withdrawalEvent
        if (event != null && !clearing.givesToPayouts(version, event, today)) {
            conflict(
                DepositAccountErrors.NOT_CLEARED_BY_PAYOUTS,
                "The product must send withdrawals to the payouts clearing account.",
            )
        }
        return version.terms
    }
}
