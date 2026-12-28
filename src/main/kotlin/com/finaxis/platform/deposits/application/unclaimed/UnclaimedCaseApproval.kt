package com.finaxis.platform.deposits.application.unclaimed

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.DepositApprovalAct
import com.finaxis.platform.deposits.application.DepositApprovalControls
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.account.DecidedMovement
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountStore
import com.finaxis.platform.deposits.application.account.DepositRemovals
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.product.DepositProductErrors
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.application.term.FinalInterest
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.DepositMovementType
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.DepositPostingEvent
import com.finaxis.platform.deposits.domain.DepositReferences
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.UnclaimedCaseStatus
import com.finaxis.platform.deposits.domain.UnclaimedDestination
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * Lets unclaimed savings leave their account (#599, ADR 0068 N10), in one posting transaction: a
 * term that still renews itself ends without loss, what the account earned is added, the whole
 * balance goes where the law says, and the account closes. Everything is judged again here.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // What one approval is checked against.
class UnclaimedCaseApproval(
    private val guard: DepositPermissionGuard,
    private val access: UnclaimedCaseAccess,
    private val cases: UnclaimedCaseStore,
    private val auditService: AuditService,
    private val controls: DepositApprovalControls,
    private val tenants: DepositTenantLookup,
    private val accounts: DepositAccountStore,
    private val interest: FinalInterest,
    private val removals: DepositRemovals,
) {
    /** Approves the proposal of the case [id]. */
    fun approve(
        actor: DepositActor,
        id: UUID,
    ): UnclaimedCase {
        val (account, case) =
            access.hold(
                actor,
                guard.mutationBranchVisibility(
                    actor.actorId,
                    actor.organisationId,
                    DepositPermissions.UNCLAIMED_ASSET_APPROVE,
                ),
                id,
                setOf(UnclaimedCaseStatus.PENDING),
            )
        val own = case.proposedBy == actor.actorId
        val organisationId = actor.organisationId
        if (own && controls.requiresSecondPerson(organisationId, DepositApprovalAct.UNCLAIMED)) {
            access.deny(
                DepositAuditActions.UNCLAIMED_APPROVE,
                actor,
                case,
                UnclaimedErrors.SELF_DECISION,
                "The person who proposed may not decide this.",
            )
        }
        val today =
            tenants.lockCurrentBusinessDate(organisationId)
                ?: conflict(
                    DepositProductErrors.BUSINESS_DATE_MISSING,
                    "The organisation has no business date.",
                )
        requireStillUnclaimed(account, case)
        interest.addTo(account, case.id, today, actor.actorId)
        val approved = cases.update(settled(actor, case, own, today), actor.actorId)
        auditService.record(
            DepositAuditCommands.unclaimed(
                DepositAuditActions.UNCLAIMED_APPROVE,
                actor.actorId,
                approved,
            ),
        )
        return approved
    }

    private fun settled(
        actor: DepositActor,
        case: UnclaimedCase,
        own: Boolean,
        today: LocalDate,
    ): UnclaimedCase {
        // Read again: its interest may just have been added.
        val scope = FamilyScope(case.organisationId, FamilyPolicy.unclaimed.family)
        val account = checkNotNull(accounts.lock(scope, case.depositAccountId))
        if (account.ledgerBalance.signum() <= 0) {
            conflict(UnclaimedErrors.ACCOUNT_NOT_READY, "Nothing is left in the account.")
        }
        val (event, status) = ENDS.getValue(case.rule.destination)
        val movement =
            removals.remove(
                account,
                DecidedMovement(
                    type = DepositMovementType.UNCLAIMED,
                    event = event,
                    amount = account.ledgerBalance,
                    reference = DepositReferences.unclaimed(case.id),
                    today = today,
                    actorId = actor.actorId,
                ),
            )
        accounts.changeStatus(account, DepositAccountStatus.CLOSED, actor.actorId, today)
        return case.copy(
            status = status,
            settlement =
                UnclaimedSettlement(
                    decidedBy = actor.actorId,
                    selfApproved = own,
                    amount = account.ledgerBalance,
                    movementId = movement.id,
                ),
        )
    }

    /** A dormant account still takes money, so the member may have been here since. */
    private fun requireStillUnclaimed(
        account: DepositAccount,
        case: UnclaimedCase,
    ) {
        if (account.lastMemberActivityOn?.let { it >= case.presumedOn } == true) {
            conflict(
                UnclaimedErrors.MEMBER_RETURNED,
                "The member used the account since; ask to reactivate it instead.",
            )
        }
        val ready =
            account.status == DepositAccountStatus.DORMANT ||
                (account.status == DepositAccountStatus.OPEN && account.termRunning)
        if (!ready || account.held.total.signum() != 0) {
            conflict(
                UnclaimedErrors.ACCOUNT_NOT_READY,
                "The account is frozen, or money of it is held.",
            )
        }
    }

    private companion object {
        val ENDS =
            mapOf(
                UnclaimedDestination.AUTHORITY to
                    (DepositPostingEvent.UNCLAIMED_REMITTED to UnclaimedCaseStatus.REMITTED),
                UnclaimedDestination.SOCIETY_RESERVE to
                    (DepositPostingEvent.UNCLAIMED_TO_RESERVE to UnclaimedCaseStatus.RESERVED),
            )
    }
}
