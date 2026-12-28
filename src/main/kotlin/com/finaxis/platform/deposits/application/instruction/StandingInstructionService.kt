package com.finaxis.platform.deposits.application.instruction

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.deposits.DepositBranchVisibility
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountErrors
import com.finaxis.platform.deposits.application.account.DepositAccountReader
import com.finaxis.platform.deposits.application.account.DepositMembers
import com.finaxis.platform.deposits.application.account.LockedDepositor
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.invalid
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.application.unseen
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositAmounts
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.InstructionRunStatus
import com.finaxis.platform.deposits.domain.InstructionStatus
import com.finaxis.platform.deposits.domain.InstructionTargetType
import com.finaxis.platform.deposits.domain.TERM_TYPES
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * Records, pauses and ends what members want done with their savings again and again (#597, ADR
 * 0068 N8). Another amount or target is another instruction. Giving one takes what moving the
 * money by hand takes, because nobody is asked again when it is carried out.
 *
 * Locks: the member and the business date, then the instruction.
 */
@Service
@Transactional
class StandingInstructionService(
    private val guard: DepositPermissionGuard,
    private val accounts: DepositAccountReader,
    private val members: DepositMembers,
    private val instructions: StandingInstructionStore,
    private val reader: StandingInstructionReader,
    private val auditService: AuditService,
) {
    /** Records [terms] for the savings account [accountId]. */
    fun create(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        terms: InstructionTerms,
    ): StandingInstruction {
        val code =
            if (terms.target.type == InstructionTargetType.PAYOUT) {
                DepositPermissions.SAVINGS_WITHDRAW
            } else {
                DepositPermissions.SAVINGS_TRANSFER
            }
        account(actor, policy, accountId, policy.accountMaintain)
        val account = account(actor, policy, accountId, code)
        val member = lockMember(account)
        requireUsable(account)
        requireAmount(account, terms)
        requireSchedule(terms.schedule, member.businessDate)
        requireTarget(account, member, terms.target)
        val created =
            instructions.add(
                account.organisationId,
                account.id,
                terms,
                member.businessDate,
                actor.actorId,
            )
        audit(DepositAuditActions.INSTRUCTION_CREATE, actor, account, created)
        return created
    }

    /** Stops the instruction until it is resumed; a due date that waits to be retried is over. */
    fun pause(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        instructionId: UUID,
    ): StandingInstruction {
        val (account, member, instruction) = lock(actor, policy, accountId, instructionId)
        requireStatus(instruction, InstructionStatus.ACTIVE)
        giveUp(instruction, member.businessDate, actor.actorId)
        return instructions.move(instruction, InstructionStatus.PAUSED, null, actor.actorId).also {
            audit(DepositAuditActions.INSTRUCTION_PAUSE, actor, account, it)
        }
    }

    /** Resumes a paused instruction from its next due date on; what it missed stays missed. */
    fun resume(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        instructionId: UUID,
    ): StandingInstruction {
        val (account, member, instruction) = lock(actor, policy, accountId, instructionId)
        requireStatus(instruction, InstructionStatus.PAUSED)
        val next =
            instruction.terms.schedule.nextAfter(member.businessDate)
                ?: conflict(
                    StandingInstructionErrors.STATE_INVALID,
                    "The instruction has no due date left.",
                )
        return instructions.move(instruction, InstructionStatus.ACTIVE, next, actor.actorId).also {
            audit(DepositAuditActions.INSTRUCTION_RESUME, actor, account, it)
        }
    }

    /** Ends the instruction for good. */
    fun end(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        instructionId: UUID,
    ): StandingInstruction {
        val (account, member, instruction) = lock(actor, policy, accountId, instructionId)
        if (instruction.status == InstructionStatus.ENDED) {
            conflict(StandingInstructionErrors.STATE_INVALID, "The instruction is over.")
        }
        giveUp(instruction, member.businessDate, actor.actorId)
        return instructions.move(instruction, InstructionStatus.ENDED, null, actor.actorId).also {
            audit(DepositAuditActions.INSTRUCTION_END, actor, account, it)
        }
    }

    private fun requireUsable(account: DepositAccount) {
        if (account.status == DepositAccountStatus.CLOSED) {
            conflict(DepositAccountErrors.ACCOUNT_CLOSED, "The account is closed.")
        }
        val policy = FamilyPolicy.of(account.family)
        if (policy.withdrawalEvent == null || account.productType in TERM_TYPES) {
            conflict(
                StandingInstructionErrors.ACCOUNT_INVALID,
                "Money does not leave the account this way.",
            )
        }
    }

    private fun requireAmount(
        account: DepositAccount,
        terms: InstructionTerms,
    ) {
        val amount = terms.amount
        if (amount.signum() <= 0 || !DepositAmounts.fits(amount, account.currencyCode)) {
            invalid(
                DepositAccountErrors.AMOUNT_INVALID,
                "The amount must be positive and fit the currency.",
            )
        }
    }

    private fun requireSchedule(
        schedule: InstructionSchedule,
        today: LocalDate,
    ) {
        val endsBefore = schedule.endsOn?.let { it < schedule.startsOn } ?: false
        if (schedule.startsOn <= today || endsBefore || schedule.retries !in 0..MOST_RETRIES) {
            invalid(
                StandingInstructionErrors.SCHEDULE_INVALID,
                "An instruction starts after today, ends no earlier, and is retried for at most " +
                    "$MOST_RETRIES days.",
            )
        }
    }

    /** Exactly what the type of the target needs is stated, and it is the member's own. */
    private fun requireTarget(
        account: DepositAccount,
        member: LockedDepositor,
        target: InstructionTarget,
    ) {
        if (!isWhole(target) || target.accountId?.let { isOwn(account, it) } == false) {
            invalid(
                StandingInstructionErrors.TARGET_INVALID,
                "The money goes to another account of the member's, to what they owe, or to them.",
            )
        }
        if (target.type == InstructionTargetType.PAYOUT && !member.isSignedBy(target.signedBy)) {
            invalid(
                DepositAccountErrors.SIGNATORIES_INSUFFICIENT,
                "The signatories named do not satisfy the member's mandate.",
            )
        }
    }

    private fun isWhole(target: InstructionTarget): Boolean {
        val type = target.type
        return (target.accountId != null) == (type == InstructionTargetType.DEPOSIT_ACCOUNT) &&
            (target.obligation == null || type == InstructionTargetType.OBLIGATION) &&
            target.obligation != ObligationType.DEPOSIT &&
            (target.signedBy.isEmpty() || type == InstructionTargetType.PAYOUT)
    }

    private fun isOwn(
        from: DepositAccount,
        targetId: UUID,
    ): Boolean {
        val policy = FamilyPolicy.of(from.family)
        val target =
            FamilyPolicy.all
                .filter { policy.transferTo(it) != null }
                .firstNotNullOfOrNull {
                    accounts.account(FamilyScope(from.organisationId, it.family), targetId, null)
                }
        return target != null &&
            target.id != from.id &&
            target.memberId == from.memberId &&
            target.status != DepositAccountStatus.CLOSED &&
            target.productType !in TERM_TYPES
    }

    private fun requireStatus(
        instruction: StandingInstruction,
        status: InstructionStatus,
    ) {
        if (instruction.status != status) {
            conflict(
                StandingInstructionErrors.STATE_INVALID,
                "The instruction is not ${status.name}.",
            )
        }
    }

    /** A due date that was refused and waits for tomorrow is not tried again. */
    private fun giveUp(
        instruction: StandingInstruction,
        today: LocalDate,
        actorId: UUID,
    ) {
        val run = instruction.nextRunOn?.let { instructions.run(instruction, it) } ?: return
        if (run.status == InstructionRunStatus.RETRYING) {
            instructions.record(
                instruction,
                InstructionOutcome(InstructionRunStatus.FAILED, today, run.failureCode),
                actorId,
            )
        }
    }

    private fun lock(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        instructionId: UUID,
    ): Triple<DepositAccount, LockedDepositor, StandingInstruction> {
        val visibility = visibility(actor, policy.accountMaintain)
        val account = account(actor, policy, accountId, visibility)
        reader.find(actor.organisationId, accountId, instructionId) ?: throw unseen(visibility)
        val member = lockMember(account)
        return Triple(
            account,
            member,
            checkNotNull(instructions.lock(actor.organisationId, instructionId)),
        )
    }

    private fun account(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        code: String,
    ): DepositAccount = account(actor, policy, accountId, visibility(actor, code))

    private fun account(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        visibility: DepositBranchVisibility,
    ): DepositAccount =
        accounts.account(
            FamilyScope(actor.organisationId, policy.family),
            accountId,
            visibility.restriction,
        ) ?: throw unseen(visibility)

    private fun visibility(
        actor: DepositActor,
        code: String,
    ): DepositBranchVisibility =
        guard.mutationBranchVisibility(actor.actorId, actor.organisationId, code)

    private fun lockMember(account: DepositAccount): LockedDepositor =
        checkNotNull(members.lockAdmitted(account.organisationId, account.memberId)) {
            "An account belongs to an admitted member."
        }

    private fun audit(
        action: String,
        actor: DepositActor,
        account: DepositAccount,
        instruction: StandingInstruction,
    ) = auditService.record(
        DepositAuditCommands.instruction(action, actor.actorId, account, instruction),
    )

    private companion object {
        const val MOST_RETRIES = 5
    }
}
