package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.deposits.application.instruction.DueInstructionId
import com.finaxis.platform.deposits.application.instruction.InstructionOutcome
import com.finaxis.platform.deposits.application.instruction.InstructionRun
import com.finaxis.platform.deposits.application.instruction.InstructionSchedule
import com.finaxis.platform.deposits.application.instruction.InstructionTarget
import com.finaxis.platform.deposits.application.instruction.InstructionTerms
import com.finaxis.platform.deposits.application.instruction.StandingInstruction
import com.finaxis.platform.deposits.application.instruction.StandingInstructionReader
import com.finaxis.platform.deposits.application.instruction.StandingInstructionStore
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.domain.DepositFamily
import com.finaxis.platform.deposits.domain.InstructionFrequency
import com.finaxis.platform.deposits.domain.InstructionKind
import com.finaxis.platform.deposits.domain.InstructionRunStatus
import com.finaxis.platform.deposits.domain.InstructionStatus
import com.finaxis.platform.deposits.domain.InstructionTargetType
import com.finaxis.platform.jooq.tables.records.StandingInstructionRecord
import com.finaxis.platform.jooq.tables.records.StandingInstructionRunRecord
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import com.finaxis.platform.jooq.tables.references.STANDING_INSTRUCTION
import com.finaxis.platform.jooq.tables.references.STANDING_INSTRUCTION_RUN
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** `standing_instruction` and `standing_instruction_run` (`V134`); tenant-scoped throughout. */
@Component
class JooqStandingInstructionStore(
    private val dsl: DSLContext,
) : StandingInstructionStore,
    StandingInstructionReader {
    override fun add(
        organisationId: UUID,
        fromAccountId: UUID,
        terms: InstructionTerms,
        givenOn: LocalDate,
        actorId: UUID,
    ): StandingInstruction {
        val now = DSL.currentOffsetDateTime()
        val (kind, amount, target) = terms
        val schedule = terms.schedule
        val currency = currencyOf(organisationId, fromAccountId)
        return dsl
            .insertInto(STANDING_INSTRUCTION)
            .set(STANDING_INSTRUCTION.ORGANISATION_ID, organisationId)
            .set(STANDING_INSTRUCTION.FROM_ACCOUNT_ID, fromAccountId)
            .set(STANDING_INSTRUCTION.DEPOSIT_FAMILY, DepositFamily.FOSA.name)
            .set(STANDING_INSTRUCTION.KIND, kind.name)
            .set(STANDING_INSTRUCTION.AMOUNT, amount)
            .set(STANDING_INSTRUCTION.TARGET_TYPE, target.type.name)
            .set(STANDING_INSTRUCTION.TARGET_ACCOUNT_ID, target.accountId)
            .set(STANDING_INSTRUCTION.TARGET_OBLIGATION, target.obligation?.name)
            .set(
                STANDING_INSTRUCTION.SIGNED_BY,
                target.signedBy
                    .takeIf { it.isNotEmpty() }
                    ?.sorted()
                    ?.toTypedArray<UUID?>(),
            ).set(STANDING_INSTRUCTION.FREQUENCY, schedule.frequency.name)
            .set(STANDING_INSTRUCTION.GIVEN_ON, givenOn)
            .set(STANDING_INSTRUCTION.STARTS_ON, schedule.startsOn)
            .set(STANDING_INSTRUCTION.ENDS_ON, schedule.endsOn)
            .set(STANDING_INSTRUCTION.NEXT_RUN_ON, schedule.startsOn)
            .set(STANDING_INSTRUCTION.RETRIES, schedule.retries.toShort())
            .set(STANDING_INSTRUCTION.STATUS, InstructionStatus.ACTIVE.name)
            .set(STANDING_INSTRUCTION.CREATED_AT, now)
            .set(STANDING_INSTRUCTION.CREATED_BY, actorId)
            .set(STANDING_INSTRUCTION.UPDATED_AT, now)
            .set(STANDING_INSTRUCTION.UPDATED_BY, actorId)
            .returning()
            .fetchSingle()
            .toInstruction(currency)
    }

    override fun lock(
        organisationId: UUID,
        id: UUID,
    ): StandingInstruction? =
        dsl
            .selectFrom(STANDING_INSTRUCTION)
            .where(STANDING_INSTRUCTION.ORGANISATION_ID.eq(organisationId))
            .and(STANDING_INSTRUCTION.ID.eq(id))
            .forUpdate()
            .fetchOne { it.toInstruction() }

    override fun move(
        instruction: StandingInstruction,
        status: InstructionStatus,
        nextRunOn: LocalDate?,
        actorId: UUID,
    ): StandingInstruction =
        dsl
            .update(STANDING_INSTRUCTION)
            .set(STANDING_INSTRUCTION.STATUS, status.name)
            .set(STANDING_INSTRUCTION.NEXT_RUN_ON, nextRunOn)
            .set(STANDING_INSTRUCTION.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(STANDING_INSTRUCTION.UPDATED_BY, actorId)
            .set(STANDING_INSTRUCTION.ROW_VERSION, STANDING_INSTRUCTION.ROW_VERSION.plus(1))
            .where(STANDING_INSTRUCTION.ORGANISATION_ID.eq(instruction.organisationId))
            .and(STANDING_INSTRUCTION.ID.eq(instruction.id))
            .returning()
            .fetchSingle()
            .toInstruction(instruction.currencyCode)

    override fun run(
        instruction: StandingInstruction,
        dueOn: LocalDate,
    ): InstructionRun? =
        dsl
            .selectFrom(STANDING_INSTRUCTION_RUN)
            .where(STANDING_INSTRUCTION_RUN.ORGANISATION_ID.eq(instruction.organisationId))
            .and(STANDING_INSTRUCTION_RUN.STANDING_INSTRUCTION_ID.eq(instruction.id))
            .and(STANDING_INSTRUCTION_RUN.DUE_ON.eq(dueOn))
            .fetchOne { it.toRun() }

    override fun record(
        instruction: StandingInstruction,
        outcome: InstructionOutcome,
        actorId: UUID,
    ): InstructionRun {
        val now = DSL.currentOffsetDateTime()
        val run = STANDING_INSTRUCTION_RUN
        val stated =
            mapOf(
                run.STATUS to outcome.status.name,
                run.ATTEMPTED_ON to outcome.on,
                run.FAILURE_CODE to outcome.failureCode,
                run.MOVEMENT_ID to outcome.movementId,
                run.UPDATED_AT to now,
                run.UPDATED_BY to actorId,
            )
        return dsl
            .insertInto(run)
            .set(stated)
            .set(run.ORGANISATION_ID, instruction.organisationId)
            .set(run.STANDING_INSTRUCTION_ID, instruction.id)
            .set(run.DUE_ON, checkNotNull(instruction.nextRunOn))
            .set(run.ATTEMPTS, 1.toShort())
            .set(run.CREATED_AT, now)
            .set(run.CREATED_BY, actorId)
            .onConflict(run.ORGANISATION_ID, run.STANDING_INSTRUCTION_ID, run.DUE_ON)
            .doUpdate()
            .set(stated)
            .set(run.ATTEMPTS, run.ATTEMPTS.plus(1))
            .set(run.ROW_VERSION, run.ROW_VERSION.plus(1))
            .returning()
            .fetchSingle()
            .toRun()
    }

    override fun due(
        organisationId: UUID,
        on: LocalDate,
        after: UUID?,
        limit: Int,
    ): List<DueInstructionId> =
        dsl
            .select(STANDING_INSTRUCTION.ID, DEPOSIT_ACCOUNT.MEMBER_ID)
            .from(STANDING_INSTRUCTION)
            .join(DEPOSIT_ACCOUNT)
            .on(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(STANDING_INSTRUCTION.ORGANISATION_ID))
            .and(DEPOSIT_ACCOUNT.ID.eq(STANDING_INSTRUCTION.FROM_ACCOUNT_ID))
            .where(STANDING_INSTRUCTION.ORGANISATION_ID.eq(organisationId))
            .and(STANDING_INSTRUCTION.STATUS.eq(DSL.inline(InstructionStatus.ACTIVE.name)))
            .and(STANDING_INSTRUCTION.NEXT_RUN_ON.le(on))
            .and(after?.let(STANDING_INSTRUCTION.ID::gt) ?: DSL.noCondition())
            .orderBy(STANDING_INSTRUCTION.ID)
            .limit(limit)
            .fetch { DueInstructionId(checkNotNull(it.value1()), checkNotNull(it.value2())) }

    override fun find(
        organisationId: UUID,
        accountId: UUID,
        id: UUID,
    ): StandingInstruction? =
        dsl
            .selectFrom(STANDING_INSTRUCTION)
            .where(ofAccount(organisationId, accountId))
            .and(STANDING_INSTRUCTION.ID.eq(id))
            .fetchOne { it.toInstruction() }

    override fun page(
        organisationId: UUID,
        accountId: UUID,
        page: Int,
        size: Int,
    ): DepositPage<StandingInstruction> {
        val condition = ofAccount(organisationId, accountId)
        val currency = currencyOf(organisationId, accountId)
        return DepositPage(
            totalItems = dsl.fetchCount(STANDING_INSTRUCTION, condition).toLong(),
            items =
                dsl
                    .selectFrom(STANDING_INSTRUCTION)
                    .where(condition)
                    .orderBy(STANDING_INSTRUCTION.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toInstruction(currency) },
        )
    }

    override fun runs(
        organisationId: UUID,
        instructionId: UUID,
        page: Int,
        size: Int,
    ): DepositPage<InstructionRun> {
        val condition =
            STANDING_INSTRUCTION_RUN.ORGANISATION_ID
                .eq(organisationId)
                .and(STANDING_INSTRUCTION_RUN.STANDING_INSTRUCTION_ID.eq(instructionId))
        return DepositPage(
            totalItems = dsl.fetchCount(STANDING_INSTRUCTION_RUN, condition).toLong(),
            items =
                dsl
                    .selectFrom(STANDING_INSTRUCTION_RUN)
                    .where(condition)
                    .orderBy(STANDING_INSTRUCTION_RUN.DUE_ON.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toRun() },
        )
    }

    private fun StandingInstructionRecord.toInstruction() =
        toInstruction(currencyOf(checkNotNull(organisationId), checkNotNull(fromAccountId)))

    private fun currencyOf(
        organisationId: UUID,
        accountId: UUID,
    ): String =
        dsl
            .select(DEPOSIT_PRODUCT.CURRENCY_CODE)
            .from(DEPOSIT_ACCOUNT)
            .join(DEPOSIT_PRODUCT)
            .on(DEPOSIT_PRODUCT.ID.eq(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID))
            .where(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(DEPOSIT_ACCOUNT.ID.eq(accountId))
            .fetchSingle { checkNotNull(it.value1()) }

    private fun ofAccount(
        organisationId: UUID,
        accountId: UUID,
    ) = STANDING_INSTRUCTION.ORGANISATION_ID
        .eq(organisationId)
        .and(STANDING_INSTRUCTION.FROM_ACCOUNT_ID.eq(accountId))
}

private fun StandingInstructionRecord.toInstruction(currency: String) =
    StandingInstruction(
        id = checkNotNull(id),
        organisationId = checkNotNull(organisationId),
        fromAccountId = checkNotNull(fromAccountId),
        currencyCode = currency,
        terms =
            InstructionTerms(
                kind = InstructionKind.valueOf(checkNotNull(kind)),
                amount = checkNotNull(amount),
                target =
                    InstructionTarget(
                        type = InstructionTargetType.valueOf(checkNotNull(targetType)),
                        accountId = targetAccountId,
                        obligation = targetObligation?.let(ObligationType::valueOf),
                        signedBy = signedBy?.filterNotNull()?.toSet().orEmpty(),
                    ),
                schedule =
                    InstructionSchedule(
                        frequency = InstructionFrequency.valueOf(checkNotNull(frequency)),
                        startsOn = checkNotNull(startsOn),
                        endsOn = endsOn,
                        retries = checkNotNull(retries).toInt(),
                    ),
            ),
        givenOn = checkNotNull(givenOn),
        nextRunOn = nextRunOn,
        status = InstructionStatus.valueOf(checkNotNull(status)),
        createdAt = checkNotNull(createdAt).toInstant(),
        rowVersion = checkNotNull(rowVersion),
    )

private fun StandingInstructionRunRecord.toRun() =
    InstructionRun(
        id = checkNotNull(id),
        dueOn = checkNotNull(dueOn),
        status = InstructionRunStatus.valueOf(checkNotNull(status)),
        attempts = checkNotNull(attempts).toInt(),
        attemptedOn = checkNotNull(attemptedOn),
        failureCode = failureCode,
        movementId = movementId,
    )
