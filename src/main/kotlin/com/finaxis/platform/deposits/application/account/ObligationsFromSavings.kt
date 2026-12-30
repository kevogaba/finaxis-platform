package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.MemberObligationPayment
import com.finaxis.platform.common.payments.MemberObligationPayments
import com.finaxis.platform.common.payments.ObligationQuery
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.FamilyPolicy
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** An [amount] of [account] to pay what its member owes with. */
data class SavingsForObligation(
    val account: DepositAccount,
    /** The account's member, held. */
    val member: LockedDepositor,
    val actorId: UUID,
    /** What to pay, or null for the order of the by-laws. */
    val type: ObligationType?,
    val amount: BigDecimal,
) {
    override fun toString(): String = "SavingsForObligation(account=${account.id})"
}

/**
 * Pays what a member owes the society with their savings (#597, ADR 0068 N8): the money leaves the
 * account into receipts clearing, and each product takes its part from there, all together or not
 * at all. The caller has authorised the act.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class ObligationsFromSavings(
    private val versions: DepositProductVersionStore,
    private val clearing: DepositClearing,
    private val movements: DepositMovementService,
    private val obligations: MemberObligationPayments,
) {
    /** What [member] should pay of [type], or of everything, by the end of the month. */
    fun owed(
        account: DepositAccount,
        member: LockedDepositor,
        type: ObligationType?,
    ): BigDecimal =
        obligations.owed(
            ObligationQuery(account.organisationId, member.memberId, member.businessDate),
            type,
        )

    /** Pays [payment], or refuses it when the member owes less. */
    fun pay(payment: SavingsForObligation): DepositMovement {
        val (account, member) = payment
        if (!member.mayTakeOut) {
            conflict(
                DepositAccountErrors.MEMBER_RESTRICTED,
                "The member may not take money out as they stand.",
            )
        }
        requireCleared(account, member.businessDate)
        // Named before the write: the movement and what it pays carry it.
        val transferId = uuidV7()
        val movement =
            movements.payOwed(
                PayOwedCommand(
                    organisationId = account.organisationId,
                    actorId = payment.actorId,
                    transferId = transferId,
                    accountId = account.id,
                    amount = payment.amount,
                    today = member.businessDate,
                ),
            )
        obligations.pay(
            MemberObligationPayment(
                query =
                    ObligationQuery(
                        account.organisationId,
                        member.memberId,
                        member.businessDate,
                    ),
                actorId = payment.actorId,
                type = payment.type,
                amount = payment.amount,
                currencyCode = account.currencyCode,
                fromBranchId = account.branchId,
                sourceId = transferId,
            ),
        )
        return movement
    }

    private fun requireCleared(
        account: DepositAccount,
        today: LocalDate,
    ) {
        val event = FamilyPolicy.of(account.family).obligationEvent ?: return
        val version =
            versions.inForce(
                FamilyScope(account.organisationId, account.family),
                account.depositProductId,
                today,
            ) ?: conflict(
                DepositAccountErrors.PRODUCT_NOT_IN_FORCE,
                "No approved terms of the product are in force.",
            )
        if (!clearing.givesToReceipts(version, event, today)) {
            conflict(
                DepositAccountErrors.NOT_CLEARED_TO_RECEIPTS,
                "The product must send what pays an obligation to the receipts clearing account.",
            )
        }
    }
}
