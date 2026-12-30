package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.declaration.DeclaredShare
import com.finaxis.platform.deposits.application.declaration.InterestDeclaration
import com.finaxis.platform.deposits.application.leaving.LeavingDeposits
import com.finaxis.platform.deposits.application.leaving.UnfinishedDeposits
import com.finaxis.platform.deposits.domain.DeclarationKind
import com.finaxis.platform.deposits.domain.DeclarationStatus
import com.finaxis.platform.deposits.domain.DepositRequestStatus
import com.finaxis.platform.deposits.domain.InstructionStatus
import com.finaxis.platform.deposits.domain.OffsetStatus
import com.finaxis.platform.deposits.domain.WithdrawalStatus
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT_REQUEST
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_OFFSET
import com.finaxis.platform.jooq.tables.references.DEPOSIT_OPENING_LINE
import com.finaxis.platform.jooq.tables.references.REBATE_ALLOCATION
import com.finaxis.platform.jooq.tables.references.REBATE_DECLARATION
import com.finaxis.platform.jooq.tables.references.SAVINGS_WITHDRAWAL
import com.finaxis.platform.jooq.tables.references.STANDING_INSTRUCTION
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Table
import org.jooq.TableField
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Reads what a leaving member holds and what still waits (#600); tenant-scoped throughout. */
@Component
class JooqLeavingDeposits(
    private val dsl: DSLContext,
) : LeavingDeposits {
    override fun accounts(
        organisationId: UUID,
        memberId: UUID,
    ): List<DepositAccount> =
        dsl
            .selectDepositAccounts(
                organisationId,
                DEPOSIT_ACCOUNT.MEMBER_ID.eq(memberId).and(notClosed()),
            ).orderBy(DEPOSIT_ACCOUNT.ID)
            .fetch { it.toDepositAccount() }

    override fun unfinished(
        organisationId: UUID,
        memberId: UUID,
        batchId: UUID?,
    ): UnfinishedDeposits {
        val request = DEPOSIT_ACCOUNT_REQUEST
        val instruction = STANDING_INSTRUCTION
        val theirs =
            DEPOSIT_ACCOUNT.ORGANISATION_ID
                .eq(organisationId)
                .and(DEPOSIT_ACCOUNT.MEMBER_ID.eq(memberId))
                .and(notClosed())

        fun waits(
            table: Table<*>,
            account: TableField<*, UUID?>,
            condition: Condition,
        ): Boolean =
            dsl.fetchExists(
                dsl
                    .selectOne()
                    .from(table)
                    .join(DEPOSIT_ACCOUNT)
                    .on(DEPOSIT_ACCOUNT.ID.eq(account))
                    .where(theirs)
                    .and(condition),
            )
        return UnfinishedDeposits(
            requested =
                waits(
                    request,
                    request.DEPOSIT_ACCOUNT_ID,
                    request.ORGANISATION_ID
                        .eq(organisationId)
                        .and(request.STATUS.eq(DepositRequestStatus.PENDING.name)),
                ),
            offsetting =
                waits(
                    DEPOSIT_OFFSET,
                    DEPOSIT_OFFSET.DEPOSIT_ACCOUNT_ID,
                    DEPOSIT_OFFSET.ORGANISATION_ID
                        .eq(organisationId)
                        .and(DEPOSIT_OFFSET.STATUS.eq(OffsetStatus.PENDING.name)),
                ),
            opening = batchId != null && isInBatch(organisationId, memberId, batchId),
            withdrawing =
                waits(
                    SAVINGS_WITHDRAWAL,
                    SAVINGS_WITHDRAWAL.DEPOSIT_ACCOUNT_ID,
                    SAVINGS_WITHDRAWAL.ORGANISATION_ID
                        .eq(organisationId)
                        .and(SAVINGS_WITHDRAWAL.STATUS.eq(WithdrawalStatus.NOTICE.name)),
                ),
            instructed =
                waits(
                    instruction,
                    instruction.FROM_ACCOUNT_ID,
                    instruction.ORGANISATION_ID
                        .eq(organisationId)
                        .and(instruction.STATUS.ne(InstructionStatus.ENDED.name)),
                ),
            unclaimed =
                dsl.fetchExists(DEPOSIT_ACCOUNT, theirs.and(unclaimedCaseOpen())),
            declaring = isDeclaring(organisationId, theirs),
        )
    }

    private fun isInBatch(
        organisationId: UUID,
        memberId: UUID,
        batchId: UUID,
    ): Boolean =
        dsl.fetchExists(
            DEPOSIT_OPENING_LINE,
            DEPOSIT_OPENING_LINE.ORGANISATION_ID.eq(organisationId),
            DEPOSIT_OPENING_LINE.OPENING_BALANCE_BATCH_ID.eq(batchId),
            DEPOSIT_OPENING_LINE.MEMBER_ID.eq(memberId),
        )

    /** Whether a year of a product the member has is declared and its shares are not all posted. */
    private fun isDeclaring(
        organisationId: UUID,
        theirs: Condition,
    ): Boolean =
        dsl.fetchExists(
            dsl
                .selectOne()
                .from(REBATE_DECLARATION)
                .join(DEPOSIT_ACCOUNT)
                .on(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID.eq(REBATE_DECLARATION.DEPOSIT_PRODUCT_ID))
                .where(REBATE_DECLARATION.ORGANISATION_ID.eq(organisationId))
                .and(theirs)
                .and(REBATE_DECLARATION.KIND.eq(DeclarationKind.YEAR.name))
                .and(REBATE_DECLARATION.STATUS.`in`(NOT_POSTED)),
        )

    override fun sharesOwed(account: DepositAccount): List<DeclaredShare> =
        dsl
            .select(
                REBATE_ALLOCATION.REBATE_DECLARATION_ID,
                REBATE_ALLOCATION.ID,
                REBATE_ALLOCATION.NET,
            ).from(REBATE_ALLOCATION)
            .join(REBATE_DECLARATION)
            .on(REBATE_DECLARATION.ORGANISATION_ID.eq(REBATE_ALLOCATION.ORGANISATION_ID))
            .and(REBATE_DECLARATION.ID.eq(REBATE_ALLOCATION.REBATE_DECLARATION_ID))
            .where(REBATE_ALLOCATION.ORGANISATION_ID.eq(account.organisationId))
            .and(REBATE_ALLOCATION.DEPOSIT_ACCOUNT_ID.eq(account.id))
            .and(stillOwed())
            .and(REBATE_DECLARATION.STATUS.`in`(PAYABLE))
            .orderBy(REBATE_ALLOCATION.REBATE_DECLARATION_ID)
            .fetch {
                DeclaredShare(
                    declarationId = checkNotNull(it.value1()),
                    allocationId = checkNotNull(it.value2()),
                    untaxed = it.value3() == null,
                )
            }

    override fun balanceDays(
        account: DepositAccount,
        today: LocalDate,
    ): BigDecimal {
        val lastYear =
            dsl
                .select(DSL.max(REBATE_DECLARATION.YEAR_END_DATE))
                .from(REBATE_DECLARATION)
                .where(REBATE_DECLARATION.ORGANISATION_ID.eq(account.organisationId))
                .and(REBATE_DECLARATION.DEPOSIT_PRODUCT_ID.eq(account.depositProductId))
                .and(REBATE_DECLARATION.KIND.eq(DeclarationKind.YEAR.name))
                .and(REBATE_DECLARATION.STATUS.`in`(PAYABLE + DeclarationStatus.PAID.name))
                .fetchOne()
                ?.value1()
        val counted =
            lastYear?.let {
                DSL.greatest(DEPOSIT_MOVEMENT.VALUE_DATE, DSL.value(it.plusDays(1)))
            } ?: DEPOSIT_MOVEMENT.VALUE_DATE
        val days = DSL.localDateDiff(DSL.value(today), counted)
        return dsl
            .select(DSL.sum(DEPOSIT_MOVEMENT.AMOUNT.mul(days)))
            .from(DEPOSIT_MOVEMENT)
            .where(DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(account.organisationId))
            .and(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID.eq(account.id))
            .and(DEPOSIT_MOVEMENT.VALUE_DATE.lt(today))
            .and(standing())
            .fetchOne()
            ?.value1() ?: BigDecimal.ZERO
    }

    override fun interimRate(
        account: DepositAccount,
        today: LocalDate,
    ): InterestDeclaration? =
        dsl
            .selectDeclarations(
                account.organisationId,
                REBATE_DECLARATION.DEPOSIT_PRODUCT_ID
                    .eq(account.depositProductId)
                    .and(REBATE_DECLARATION.KIND.eq(DeclarationKind.INTERIM.name))
                    .and(REBATE_DECLARATION.STATUS.eq(DeclarationStatus.APPROVED.name))
                    .and(REBATE_DECLARATION.EFFECTIVE_FROM.le(today)),
            ).orderBy(REBATE_DECLARATION.EFFECTIVE_FROM.desc(), REBATE_DECLARATION.ID.desc())
            .limit(1)
            .fetchOne { it.toDeclaration() }

    private companion object {
        val PAYABLE = DeclarationStatus.entries.filter { it.payable }.map { it.name }
        val NOT_POSTED =
            listOf(DeclarationStatus.DRAFT, DeclarationStatus.PENDING, DeclarationStatus.APPROVED)
                .map { it.name }
    }
}
