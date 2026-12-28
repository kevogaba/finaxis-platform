package com.finaxis.platform.deposits.application.unclaimed

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.account.DecidedMovement
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountErrors
import com.finaxis.platform.deposits.application.account.DepositAccountReader
import com.finaxis.platform.deposits.application.account.DepositAccountStore
import com.finaxis.platform.deposits.application.account.DepositMembers
import com.finaxis.platform.deposits.application.account.DepositRemovals
import com.finaxis.platform.deposits.application.account.DormantAccounts
import com.finaxis.platform.deposits.application.account.LockedDepositor
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.DepositMovementType
import com.finaxis.platform.deposits.domain.DepositPostingEvent
import com.finaxis.platform.deposits.domain.DepositReferences
import com.finaxis.platform.deposits.domain.UnclaimedCaseStatus
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Gives an account back to a member who came for it (#599, ADR 0068 N10). While the money is in
 * the account, that ends the case; money that went to the reserve comes back out of it; money the
 * authority has is claimed there.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class UnclaimedReturns(
    private val reader: DepositAccountReader,
    private val accounts: DepositAccountStore,
    private val members: DepositMembers,
    private val cases: UnclaimedCaseStore,
    private val removals: DepositRemovals,
    private val auditService: AuditService,
) : DormantAccounts {
    override fun holdMember(
        scope: FamilyScope,
        accountId: UUID,
    ) {
        // Whether they may use the account is said once the caller is seen to have it in reach.
        reader.account(scope, accountId, null)?.let(::lockMember)
    }

    override fun requireCanReturn(account: DepositAccount) {
        if (lockMember(account)?.mayTakeOut != true) {
            conflict(
                DepositAccountErrors.MEMBER_NOT_ELIGIBLE,
                "The member must be active, with identity documents that are in date.",
            )
        }
        returning(account, cases.lockLast(account))
    }

    override fun reactivate(
        account: DepositAccount,
        actorId: UUID,
    ) {
        val today = checkNotNull(lockMember(account)).businessDate
        val last = cases.lockLast(account)
        val case = returning(account, last)
        accounts.changeStatus(account, DepositAccountStatus.OPEN, actorId)
        accounts.seen(account, today, actorId)
        if (case == null) return
        val settled = case.settlement
        if (settled == null) {
            val returned =
                case.copy(
                    status = UnclaimedCaseStatus.RETURNED,
                    proposedBy = null,
                    proposedAt = null,
                )
            done(DepositAuditActions.UNCLAIMED_RETURN, returned, actorId)
            return
        }
        val movement =
            removals.putBack(
                account,
                DecidedMovement(
                    type = DepositMovementType.TRANSFER_IN,
                    event = DepositPostingEvent.UNCLAIMED_RESTORED,
                    amount = settled.amount,
                    reference = DepositReferences.unclaimedRestored(case.id),
                    today = today,
                    actorId = actorId,
                ),
            )
        done(
            DepositAuditActions.UNCLAIMED_RESTORE,
            case.copy(
                status = UnclaimedCaseStatus.RESTORED,
                restoredMovementId = movement.id,
            ),
            actorId,
        )
    }

    /** The case that ends when [account] is given back, null for one that is only dormant. */
    private fun returning(
        account: DepositAccount,
        last: UnclaimedCase?,
    ): UnclaimedCase? {
        val closed = account.status == DepositAccountStatus.CLOSED
        if (last != null && last.status.isOpen && account.status in IN_USE) return last
        if (account.status == DepositAccountStatus.DORMANT) return null
        if (closed && last?.status == UnclaimedCaseStatus.RESERVED) return last
        if (closed && last?.status in AT_AUTHORITY) {
            conflict(
                DepositAccountErrors.UNCLAIMED_AT_AUTHORITY,
                "The savings were paid to the authority; the member claims them there.",
            )
        }
        conflict(
            DepositAccountErrors.REQUEST_NOT_POSSIBLE,
            "The account is neither dormant nor unclaimed.",
        )
    }

    private fun lockMember(account: DepositAccount): LockedDepositor? =
        members.lockAdmitted(account.organisationId, account.memberId)

    private fun done(
        action: String,
        after: UnclaimedCase,
        actorId: UUID,
    ) {
        val stored = cases.update(after, actorId)
        auditService.record(DepositAuditCommands.unclaimed(action, actorId, stored))
    }

    private companion object {
        val IN_USE = setOf(DepositAccountStatus.OPEN, DepositAccountStatus.DORMANT)
        val AT_AUTHORITY = setOf(UnclaimedCaseStatus.REMITTED, UnclaimedCaseStatus.RECLAIMED)
    }
}
