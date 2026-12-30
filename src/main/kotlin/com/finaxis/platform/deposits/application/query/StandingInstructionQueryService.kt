package com.finaxis.platform.deposits.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.deposits.DepositBranchVisibility
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.application.account.DepositAccountReader
import com.finaxis.platform.deposits.application.instruction.InstructionRun
import com.finaxis.platform.deposits.application.instruction.StandingInstruction
import com.finaxis.platform.deposits.application.instruction.StandingInstructionReader
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.unseen
import com.finaxis.platform.deposits.domain.FamilyPolicy
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Names one instruction of one account. */
data class InstructionOfAccount(
    val accountId: UUID,
    val instructionId: UUID,
)

/** Reads standing instructions and their due dates, in the caller's branches (#597). */
@Service
@Transactional(readOnly = true)
class StandingInstructionQueryService(
    private val guard: DepositPermissionGuard,
    private val accounts: DepositAccountReader,
    private val instructions: StandingInstructionReader,
) {
    /** A page of the instructions of one account, newest first. */
    @GatedRead
    fun list(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        page: Int,
        size: Int,
    ): DepositPage<StandingInstruction> {
        val visibility = visibility(actor, policy)
        requireValidPage(page, size)
        requireAccount(actor, policy, accountId, visibility)
        return instructions.page(actor.organisationId, accountId, page, size)
    }

    /** A page of the due dates of one instruction that were tried, newest first. */
    @GatedRead
    fun runs(
        actor: DepositActor,
        policy: FamilyPolicy,
        of: InstructionOfAccount,
        page: Int,
        size: Int,
    ): DepositPage<InstructionRun> {
        val visibility = visibility(actor, policy)
        requireValidPage(page, size)
        requireAccount(actor, policy, of.accountId, visibility)
        instructions.find(actor.organisationId, of.accountId, of.instructionId)
            ?: throw unseen(visibility)
        return instructions.runs(actor.organisationId, of.instructionId, page, size)
    }

    private fun visibility(
        actor: DepositActor,
        policy: FamilyPolicy,
    ): DepositBranchVisibility {
        val visibility =
            guard.branchVisibility(actor.actorId, actor.organisationId, policy.accountView)
        if (visibility.restriction?.isEmpty() == true) {
            throw MissingPermissionException(policy.accountView)
        }
        return visibility
    }

    private fun requireAccount(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        visibility: DepositBranchVisibility,
    ) {
        val scope = FamilyScope(actor.organisationId, policy.family)
        accounts.account(scope, accountId, visibility.restriction) ?: throw unseen(visibility)
    }
}
