package com.finaxis.platform.deposits.application.instruction

import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.domain.InstructionFrequency
import com.finaxis.platform.deposits.domain.InstructionKind
import com.finaxis.platform.deposits.domain.InstructionRunStatus
import com.finaxis.platform.deposits.domain.InstructionStatus
import com.finaxis.platform.deposits.domain.InstructionTargetType
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** Where an instruction's money goes. */
data class InstructionTarget(
    val type: InstructionTargetType,
    /** For `DEPOSIT_ACCOUNT`, the member's other account. */
    val accountId: UUID? = null,
    /** For `OBLIGATION`, what is paid; null for the order of the by-laws. */
    val obligation: ObligationType? = null,
    /** For `PAYOUT` to a joint, group or company member, who signed, by member id. */
    val signedBy: Set<UUID> = emptySet(),
)

/** When an instruction is carried out. */
data class InstructionSchedule(
    val frequency: InstructionFrequency,
    val startsOn: LocalDate,
    /** The last day it may be due; null for until it is ended. */
    val endsOn: LocalDate?,
    /** How many more days it is tried after it was refused. */
    val retries: Int,
) {
    /** The first due date after [day], or null when it is over by then. */
    fun nextAfter(day: LocalDate): LocalDate? =
        frequency.nextAfter(startsOn, day).takeUnless { endsOn != null && it > endsOn }
}

/** What a member wants done again and again; none of it ever changes. */
data class InstructionTerms(
    val kind: InstructionKind,
    /** What to move, or for `SWEEP_ABOVE` what stays in the account. */
    val amount: BigDecimal,
    val target: InstructionTarget,
    val schedule: InstructionSchedule,
) {
    override fun toString(): String = "InstructionTerms(kind=$kind, target=$target)"
}

/** A standing instruction on a savings account (`V134`). */
data class StandingInstruction(
    val id: UUID,
    val organisationId: UUID,
    val fromAccountId: UUID,
    /** The account's currency. */
    val currencyCode: String,
    val terms: InstructionTerms,
    /** The business date it was given on, from which the notice of a withdrawal runs. */
    val givenOn: LocalDate,
    /** The due date to carry out next; set while it is `ACTIVE`. */
    val nextRunOn: LocalDate?,
    val status: InstructionStatus,
    val createdAt: Instant,
    val rowVersion: Long,
) {
    override fun toString(): String = "StandingInstruction(id=$id, status=$status)"
}

/** What became of one due date of an instruction. */
data class InstructionRun(
    val id: UUID,
    val dueOn: LocalDate,
    val status: InstructionRunStatus,
    val attempts: Int,
    val attemptedOn: LocalDate,
    /** The stable code of the last refusal, while it stands. */
    val failureCode: String?,
    /** What left the account, once it was done. */
    val movementId: UUID?,
)

/** How an attempt at a due date ended. */
data class InstructionOutcome(
    val status: InstructionRunStatus,
    val on: LocalDate,
    val failureCode: String? = null,
    val movementId: UUID? = null,
)

/** An instruction that is due, and whose it is: the member is locked first (N15). */
data class DueInstructionId(
    val id: UUID,
    val memberId: UUID,
)

/**
 * The write port of `standing_instruction` and `standing_instruction_run` (`V134`). Every method is
 * scoped to one tenant and joins the caller's transaction.
 */
interface StandingInstructionStore {
    /** Adds an instruction for the account [fromAccountId], due first when it starts. */
    fun add(
        organisationId: UUID,
        fromAccountId: UUID,
        terms: InstructionTerms,
        givenOn: LocalDate,
        actorId: UUID,
    ): StandingInstruction

    /** The instruction [id], locked, or null. */
    fun lock(
        organisationId: UUID,
        id: UUID,
    ): StandingInstruction?

    /** Moves the locked [instruction] to [status], due next on [nextRunOn] while it is active. */
    fun move(
        instruction: StandingInstruction,
        status: InstructionStatus,
        nextRunOn: LocalDate?,
        actorId: UUID,
    ): StandingInstruction

    /** What became of [dueOn] so far, or null when it was not tried. */
    fun run(
        instruction: StandingInstruction,
        dueOn: LocalDate,
    ): InstructionRun?

    /** Records one more attempt at the due date the locked [instruction] is at. */
    fun record(
        instruction: StandingInstruction,
        outcome: InstructionOutcome,
        actorId: UUID,
    ): InstructionRun

    /** The next [limit] active instructions by id after [after] that are due by [on]. */
    fun due(
        organisationId: UUID,
        on: LocalDate,
        after: UUID?,
        limit: Int,
    ): List<DueInstructionId>
}

/** The reads of standing instructions, scoped to one tenant. */
interface StandingInstructionReader {
    /** The instruction [id] of the account [accountId], or null. */
    fun find(
        organisationId: UUID,
        accountId: UUID,
        id: UUID,
    ): StandingInstruction?

    /** A page of the account's instructions, newest first. */
    fun page(
        organisationId: UUID,
        accountId: UUID,
        page: Int,
        size: Int,
    ): DepositPage<StandingInstruction>

    /** A page of what became of the instruction's due dates, newest first. */
    fun runs(
        organisationId: UUID,
        instructionId: UUID,
        page: Int,
        size: Int,
    ): DepositPage<InstructionRun>
}
