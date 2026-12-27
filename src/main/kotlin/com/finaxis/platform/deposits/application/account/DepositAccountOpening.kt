package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.product.DepositProduct
import com.finaxis.platform.deposits.domain.DepositAccountDetails
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.InterestRoute
import org.springframework.stereotype.Component
import java.util.UUID

/** What a new account is opened with, beyond its member and product. */
data class AccountOpening(
    val details: DepositAccountDetails = DepositAccountDetails(),
    val interestRoute: InterestRoute? = null,
)

/**
 * Opens an account, empty, in the member's home branch, where it stays (ADR 0068 N3). The caller
 * holds the member, has authorised the act and has found the product's terms in force.
 */
@Component
class DepositAccountOpening(
    private val accounts: DepositAccountStore,
    private val auditService: AuditService,
) {
    /** Opens the account of [product] for [member], which the caller then holds. */
    fun open(
        policy: FamilyPolicy,
        member: LockedDepositor,
        product: DepositProduct,
        opening: AccountOpening,
        actorId: UUID,
    ): DepositAccount {
        val account =
            accounts.open(
                NewDepositAccount(
                    product = product,
                    memberId = member.memberId,
                    branchId = member.registered.homeBranchId,
                    numberStem =
                        "${policy.numberPrefix}${member.registered.memberNumber}-${product.code}",
                    details = opening.details,
                    interestRoute = opening.interestRoute,
                    openedOn = member.businessDate,
                    openedBy = actorId,
                ),
            ) ?: conflict(
                DepositAccountErrors.ACCOUNT_EXISTS,
                "The member already has this account, or one was opened at the same moment.",
            )
        auditService.record(
            DepositAuditCommands.account(DepositAuditActions.ACCOUNT_OPEN, actorId, account),
        )
        return account
    }
}
