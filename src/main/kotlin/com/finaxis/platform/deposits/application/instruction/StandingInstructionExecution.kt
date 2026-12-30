package com.finaxis.platform.deposits.application.instruction

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.messaging.MemberMessage
import com.finaxis.platform.common.messaging.MemberMessaging
import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountChecks
import com.finaxis.platform.deposits.application.account.DepositAccountErrors
import com.finaxis.platform.deposits.application.account.DepositAccountStore
import com.finaxis.platform.deposits.application.account.DepositMembers
import com.finaxis.platform.deposits.application.account.DepositMovementService
import com.finaxis.platform.deposits.application.account.LockedDepositor
import com.finaxis.platform.deposits.application.account.MemberDepositReader
import com.finaxis.platform.deposits.application.account.ObligationsFromSavings
import com.finaxis.platform.deposits.application.account.SavingsForObligation
import com.finaxis.platform.deposits.application.account.TransferDepositCommand
import com.finaxis.platform.deposits.application.account.WithdrawalOrder
import com.finaxis.platform.deposits.application.account.WithdrawalPayments
import com.finaxis.platform.deposits.application.account.WithdrawalStore
import com.finaxis.platform.deposits.application.actingFor
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.InstructionKind
import com.finaxis.platform.deposits.domain.InstructionRunStatus
import com.finaxis.platform.deposits.domain.InstructionStatus
import com.finaxis.platform.deposits.domain.InstructionTargetType
import com.finaxis.platform.member.application.policy.SocietyPolicy
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** An instruction whose due date has come, with its member and account held. */
private data class DueInstruction(
    val instruction: StandingInstruction,
    val account: DepositAccount,
    val member: LockedDepositor,
) {
    val dueOn: LocalDate = checkNotNull(instruction.nextRunOn)
}

/**
 * Carries out one due date of a standing instruction (#597, ADR 0068 N8), in the system's name:
 * nobody asks for it on the day, so it is no sign of the member either (N10). It checks no
 * permission, and has one caller. A due date is tried once a day and done once.
 *
 * Locks: the member and the business date, the instruction, the accounts in ascending order.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // What an instruction reads, moves and tells.
class StandingInstructionExecution(
    private val members: DepositMembers,
    private val held: MemberDepositReader,
    private val accounts: DepositAccountStore,
    private val checks: DepositAccountChecks,
    private val instructions: StandingInstructionStore,
    private val movements: DepositMovementService,
    private val savings: ObligationsFromSavings,
    private val withdrawals: WithdrawalPayments,
    private val paid: WithdrawalStore,
    private val society: SocietyPolicy,
    private val messaging: MemberMessaging,
) {
    /**
     * Carries out the due date the instruction [id] of [memberId] is at, or refuses, having
     * written nothing that stays. It answers whether another due date has come.
     */
    fun carryOut(
        organisationId: UUID,
        memberId: UUID,
        id: UUID,
    ): Boolean {
        val due = hold(organisationId, memberId, id) ?: return false
        val amount = amountOf(due)
        val movementId = if (amount.signum() > 0) move(due, amount) else null
        val status =
            if (movementId == null) InstructionRunStatus.NOTHING_DUE else InstructionRunStatus.DONE
        val outcome = InstructionOutcome(status, due.member.businessDate, movementId = movementId)
        instructions.record(due.instruction, outcome, SystemActor.ID)
        return advance(due)
    }

    /**
     * Records that the due date was refused for [code]. It is tried again tomorrow while retries
     * are left; then it is given up and the member is told. It answers as [carryOut] does.
     */
    fun refused(
        organisationId: UUID,
        memberId: UUID,
        id: UUID,
        code: String,
    ): Boolean {
        val due = hold(organisationId, memberId, id) ?: return false
        val before = instructions.run(due.instruction, due.dueOn)?.attempts ?: 0
        val over = before >= due.instruction.terms.schedule.retries
        val status = if (over) InstructionRunStatus.FAILED else InstructionRunStatus.RETRYING
        val run =
            instructions.record(
                due.instruction,
                InstructionOutcome(status, due.member.businessDate, failureCode = code),
                SystemActor.ID,
            )
        if (!over) return false
        messaging.request(
            MemberMessage(
                organisationId = organisationId,
                eventCode = FAILED,
                recipientKind = RecipientKind.MEMBER,
                recipientId = memberId,
                dedupeKey = "standing-instruction:${run.id}",
            ),
        )
        return advance(due)
    }

    /** Null when nothing is due, or it was tried today already. */
    private fun hold(
        organisationId: UUID,
        memberId: UUID,
        id: UUID,
    ): DueInstruction? {
        val member = checkNotNull(members.lockAdmitted(organisationId, memberId))
        val instruction =
            instructions.lock(organisationId, id)?.takeIf { isDue(it, member.businessDate) }
                ?: return null
        val families =
            held.of(organisationId, memberId).associate { it.account.id to it.account.family }
        val locked =
            listOfNotNull(instruction.fromAccountId, instruction.terms.target.accountId)
                .sorted()
                .associateWith {
                    val scope = FamilyScope(organisationId, families.getValue(it))
                    checkNotNull(accounts.lock(scope, it))
                }
        val account = locked.getValue(instruction.fromAccountId)
        if (account.status == DepositAccountStatus.CLOSED) {
            instructions.move(instruction, InstructionStatus.ENDED, null, SystemActor.ID)
            return null
        }
        return DueInstruction(instruction, account, member)
    }

    private fun isDue(
        instruction: StandingInstruction,
        today: LocalDate,
    ): Boolean {
        val dueOn = instruction.nextRunOn
        return dueOn != null &&
            dueOn <= today &&
            instructions.run(instruction, dueOn)?.attemptedOn != today
    }

    private fun amountOf(due: DueInstruction): BigDecimal {
        val (instruction, account, member) = due
        val terms = instruction.terms
        val amount =
            when (terms.kind) {
                InstructionKind.FIXED_AMOUNT -> {
                    terms.amount
                }

                InstructionKind.SWEEP_ABOVE -> {
                    val scope = FamilyScope(account.organisationId, account.family)
                    val product =
                        checks.termsOn(scope, account.depositProductId, member.businessDate)
                    // What a withdrawal costs is taken beside it, from what the member keeps.
                    val cost =
                        product.charges
                            ?.withdrawal
                            ?.takeIf { terms.target.type == InstructionTargetType.PAYOUT }
                    account.available - terms.amount.max(product.minimumBalance) -
                        (cost ?: BigDecimal.ZERO)
                }
            }
        return if (terms.target.type == InstructionTargetType.OBLIGATION) {
            amount.min(savings.owed(account, member, terms.target.obligation))
        } else {
            amount
        }
    }

    /** Moves [amount] where the instruction says; answers the movement it left by. */
    private fun move(
        due: DueInstruction,
        amount: BigDecimal,
    ): UUID {
        if (!due.member.mayTakeOut) {
            conflict(
                DepositAccountErrors.MEMBER_RESTRICTED,
                "The member may not take money out as they stand.",
            )
        }
        val from = due.account
        // A job has no request, and accounting posts only for who it is posted by.
        return actingFor(from.organisationId, SystemActor.ID, from.branchId) {
            when (due.instruction.terms.target.type) {
                InstructionTargetType.DEPOSIT_ACCOUNT -> transfer(due, amount)
                InstructionTargetType.OBLIGATION -> payOwed(due, amount)
                InstructionTargetType.PAYOUT -> payOut(due, amount)
            }
        }
    }

    private fun transfer(
        due: DueInstruction,
        amount: BigDecimal,
    ): UUID {
        val (instruction, account, member) = due
        val targetId = checkNotNull(instruction.terms.target.accountId)
        val family =
            held
                .of(account.organisationId, account.memberId)
                .first { it.account.id == targetId }
                .account.family
        return movements
            .transfer(
                TransferDepositCommand(
                    organisationId = account.organisationId,
                    actorId = SystemActor.ID,
                    transferId = uuidV7(),
                    fromAccountId = account.id,
                    toAccountId = targetId,
                    event =
                        checkNotNull(
                            FamilyPolicy.of(account.family).transferTo(FamilyPolicy.of(family)),
                        ),
                    amount = amount,
                    today = member.businessDate,
                    signedBy = emptySet(),
                ),
            ).out.id
    }

    private fun payOwed(
        due: DueInstruction,
        amount: BigDecimal,
    ): UUID =
        savings
            .pay(
                SavingsForObligation(
                    account = due.account,
                    member = due.member,
                    actorId = SystemActor.ID,
                    type = due.instruction.terms.target.obligation,
                    amount = amount,
                ),
            ).id

    private fun payOut(
        due: DueInstruction,
        amount: BigDecimal,
    ): UUID {
        val (instruction, account, member) = due
        requireNoticeOver(due, amount)
        val id = uuidV7()
        val payment =
            withdrawals.pay(
                WithdrawalOrder(
                    withdrawalId = id,
                    actorId = SystemActor.ID,
                    account = account,
                    member = member,
                    amount = amount,
                    channel = null,
                    signedBy = instruction.terms.target.signedBy,
                ),
            )
        paid.record(account, id, amount, payment, SystemActor.ID)
        return payment.movementId
    }

    /** The instruction is the notice the by-laws ask for, given on the day it was. */
    private fun requireNoticeOver(
        due: DueInstruction,
        amount: BigDecimal,
    ) {
        val today = due.member.businessDate
        val notice = society.forTenant(due.account.organisationId, today).withdrawalNotice
        if (notice != null &&
            amount > notice.above.amount &&
            today < due.instruction.givenOn.plusDays(notice.days.toLong())
        ) {
            conflict(
                DepositAccountErrors.WITHDRAWAL_NOTICE_RUNNING,
                "The days of notice are not over.",
            )
        }
    }

    /** Goes on to the next due date, or ends the instruction after its last. */
    private fun advance(due: DueInstruction): Boolean {
        val next =
            due.instruction.terms.schedule
                .nextAfter(due.dueOn)
        val status = if (next == null) InstructionStatus.ENDED else InstructionStatus.ACTIVE
        instructions.move(due.instruction, status, next, SystemActor.ID)
        return next != null && next <= due.member.businessDate
    }

    private companion object {
        const val FAILED = "member.standing_instruction.failed"
    }
}
