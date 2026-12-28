package com.finaxis.platform.deposits.application.unclaimed

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.deposits.DepositBranchVisibility
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountStore
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.application.unseen
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.UnclaimedCaseStatus
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** A case and its account, both held by the caller, the account first (ADR 0068 N15). */
data class HeldCase(
    val account: DepositAccount,
    val case: UnclaimedCase,
)

/** What every act on a case shares: the locks, and how a refusal is recorded. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class UnclaimedCaseAccess(
    private val accounts: DepositAccountStore,
    private val cases: UnclaimedCaseStore,
    private val auditService: AuditService,
) {
    /** The case [id] as it stands, for [actor], who may act where [visibility] says. */
    fun find(
        actor: DepositActor,
        visibility: DepositBranchVisibility,
        id: UUID,
    ): UnclaimedCase =
        cases.find(actor.organisationId, id, visibility.restriction)
            ?: throw unseen(visibility)

    /** The same, held with its account, once it is in one of [states]. */
    fun hold(
        actor: DepositActor,
        visibility: DepositBranchVisibility,
        id: UUID,
        states: Set<UnclaimedCaseStatus>,
    ): HeldCase {
        val found = find(actor, visibility, id)
        val scope = FamilyScope(actor.organisationId, FamilyPolicy.unclaimed.family)
        val account = checkNotNull(accounts.lock(scope, found.depositAccountId))
        val case = checkNotNull(cases.lock(actor.organisationId, id))
        requireIn(case, states)
        return HeldCase(account, case)
    }

    /** Refuses unless [case] is in one of [states]. */
    fun requireIn(
        case: UnclaimedCase,
        states: Set<UnclaimedCaseStatus>,
    ) {
        if (case.status !in states) {
            conflict(UnclaimedErrors.STATE_INVALID, "The case does not allow this any more.")
        }
    }

    /** Records the refusal `DENIED` in its own transaction, then raises the 403. */
    fun deny(
        action: String,
        actor: DepositActor,
        case: UnclaimedCase,
        code: String,
        detail: String,
    ): Nothing {
        auditService.recordIndependently(
            DepositAuditCommands.unclaimed(action, actor.actorId, case, refusalCode = code),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }
}
