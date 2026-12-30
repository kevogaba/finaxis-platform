package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.application.invalid
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.application.unseen
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.FamilyPolicy
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** Pays what a member owes with their savings when they ask an officer to (#597). */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class SavingsObligationService(
    private val guard: DepositPermissionGuard,
    private val reader: DepositAccountReader,
    private val members: DepositMembers,
    private val savings: ObligationsFromSavings,
) {
    /** Pays [amount] of what the member owes, of [type] or in the order of the by-laws. */
    fun pay(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        type: ObligationType?,
        amount: BigDecimal,
    ): DepositMovement {
        val organisation = actor.organisationId
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                organisation,
                DepositPermissions.SAVINGS_TRANSFER,
            )
        val account =
            reader.account(
                FamilyScope(organisation, policy.family),
                accountId,
                visibility.restriction,
            ) ?: throw unseen(visibility)
        if (type == ObligationType.DEPOSIT) {
            invalid(
                DepositAccountErrors.DESTINATION_INVALID,
                "Money moves into another account by a transfer.",
            )
        }
        val member =
            checkNotNull(members.lockAdmitted(organisation, account.memberId)) {
                "An account belongs to an admitted member."
            }
        return savings.pay(SavingsForObligation(account, member, actor.actorId, type, amount))
    }
}
