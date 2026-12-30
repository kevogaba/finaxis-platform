package com.finaxis.platform.segregation

import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT_REQUEST
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_CHARGE_RUN
import com.finaxis.platform.jooq.tables.references.DEPOSIT_CONTRIBUTION_PLAN
import com.finaxis.platform.jooq.tables.references.DEPOSIT_HOLD
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_OFFSET
import com.finaxis.platform.jooq.tables.references.DEPOSIT_OPENING_LINE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_REFUND
import com.finaxis.platform.jooq.tables.references.DEPOSIT_TERM
import com.finaxis.platform.jooq.tables.references.INTEREST_ACCRUAL_RUN
import com.finaxis.platform.jooq.tables.references.REBATE_ALLOCATION
import com.finaxis.platform.jooq.tables.references.REBATE_DECLARATION
import com.finaxis.platform.jooq.tables.references.REBATE_PAYMENT_RETURN
import com.finaxis.platform.jooq.tables.references.REGULATORY_PACK_VERSION
import com.finaxis.platform.jooq.tables.references.SAVINGS_WITHDRAWAL
import com.finaxis.platform.jooq.tables.references.STANDING_INSTRUCTION
import com.finaxis.platform.jooq.tables.references.STANDING_INSTRUCTION_RUN
import com.finaxis.platform.jooq.tables.references.UNCLAIMED_ASSET_CASE
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Plants one member's deposit account and savings account (#588), each with a movement, a
 * legal hold, a PENDING request and a line of the tenant's draft opening batch (#591), as rows:
 * money comes in through a receipt, which says nothing about segregation.
 */
internal class DepositAccountSeeder(
    private val dsl: DSLContext,
) {
    private val now: OffsetDateTime = OffsetDateTime.now()

    /** The accounts of [holder] in the two products of [products], which name the year too. */
    fun seed(
        holder: ShareAccountSeeder.Holder,
        products: Map<ResourceKind, UUID>,
    ): Map<ResourceKind, UUID> {
        val bosa = account(holder, products.getValue(ResourceKind.BOSA_PRODUCT), "BOSA")
        val savings = account(holder, products.getValue(ResourceKind.SAVINGS_PRODUCT), "FOSA")
        val instruction = instruction(holder, savings)
        opens(holder, products.getValue(ResourceKind.BOSA_PRODUCT), "BOSA", null)
        opens(holder, products.getValue(ResourceKind.SAVINGS_PRODUCT), "FOSA", "OLD-1")
        val fixed = fixed(holder, products)
        val exit = products.getValue(ResourceKind.MEMBER_EXIT)
        val paidIn = movement(holder, bosa, "BOSA")
        val saved = movement(holder, savings, "FOSA")
        chargeRun(holder, products.getValue(ResourceKind.SAVINGS_PRODUCT))
        return mapOf(
            ResourceKind.BOSA_ACCOUNT to bosa,
            ResourceKind.BOSA_MOVEMENT to paidIn,
            ResourceKind.BOSA_REFUND to refund(holder, bosa, paidIn, exit),
            ResourceKind.BOSA_OFFSET to offset(holder, bosa),
            ResourceKind.BOSA_CONTRIBUTION_PLAN to plan(holder, bosa),
            ResourceKind.BOSA_HOLD to hold(holder, bosa),
            ResourceKind.BOSA_ACCOUNT_REQUEST to request(holder, bosa),
            ResourceKind.BOSA_INTEREST_DECLARATION to declaration(holder, products, bosa),
            ResourceKind.SAVINGS_ACCOUNT to savings,
            ResourceKind.FIXED_SAVINGS_ACCOUNT to fixed,
            ResourceKind.SAVINGS_INTEREST_RUN to
                interestRun(holder, products.getValue(ResourceKind.SAVINGS_PRODUCT)),
            ResourceKind.SAVINGS_MOVEMENT to saved,
            ResourceKind.SAVINGS_REFUND to refund(holder, savings, saved, exit),
            ResourceKind.SAVINGS_OFFSET to offset(holder, savings),
            ResourceKind.SAVINGS_HOLD to hold(holder, savings),
            ResourceKind.SAVINGS_TERM to
                term(holder, savings, products.getValue(ResourceKind.SAVINGS_PRODUCT_VERSION)),
            ResourceKind.SAVINGS_WITHDRAWAL to notice(holder, savings),
            ResourceKind.STANDING_INSTRUCTION to instruction,
            ResourceKind.STANDING_INSTRUCTION_RUN to instructionRun(holder, instruction),
            ResourceKind.SAVINGS_ACCOUNT_REQUEST to request(holder, savings),
            ResourceKind.UNCLAIMED_CASE to unclaimed(holder, savings),
        )
    }

    /** A second savings account, on which a term runs: only one of those can be ended early. */
    private fun fixed(
        holder: ShareAccountSeeder.Holder,
        products: Map<ResourceKind, UUID>,
    ): UUID {
        val owner = holder.copy(marker = "${holder.marker}-T")
        val account = account(owner, products.getValue(ResourceKind.SAVINGS_PRODUCT), "FOSA")
        movement(owner, account, "FOSA")
        term(owner, account, products.getValue(ResourceKind.SAVINGS_PRODUCT_VERSION), "RUNNING")
        return account
    }

    private fun opens(
        holder: ShareAccountSeeder.Holder,
        product: UUID,
        family: String,
        oldNumber: String?,
    ) {
        dsl
            .insertInto(DEPOSIT_OPENING_LINE)
            .set(DEPOSIT_OPENING_LINE.ORGANISATION_ID, holder.organisation)
            .set(DEPOSIT_OPENING_LINE.OPENING_BALANCE_BATCH_ID, holder.openingBatch)
            .set(DEPOSIT_OPENING_LINE.MEMBER_ID, holder.member)
            .set(DEPOSIT_OPENING_LINE.DEPOSIT_PRODUCT_ID, product)
            .set(DEPOSIT_OPENING_LINE.DEPOSIT_FAMILY, family)
            .set(DEPOSIT_OPENING_LINE.BRANCH_ID, holder.branch)
            .set(DEPOSIT_OPENING_LINE.ACCOUNT_NUMBER_STEM, "${holder.marker}-$family")
            .set(DEPOSIT_OPENING_LINE.LINE_REFERENCE, oldNumber)
            .set(DEPOSIT_OPENING_LINE.AMOUNT, AMOUNT)
            .set(DEPOSIT_OPENING_LINE.CREATED_AT, now)
            .set(DEPOSIT_OPENING_LINE.UPDATED_AT, now)
            .execute()
    }

    private fun account(
        holder: ShareAccountSeeder.Holder,
        product: UUID,
        family: String,
    ): UUID =
        dsl
            .insertInto(DEPOSIT_ACCOUNT)
            .set(DEPOSIT_ACCOUNT.ORGANISATION_ID, holder.organisation)
            .set(DEPOSIT_ACCOUNT.MEMBER_ID, holder.member)
            .set(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID, product)
            .set(DEPOSIT_ACCOUNT.DEPOSIT_FAMILY, family)
            .set(DEPOSIT_ACCOUNT.BRANCH_ID, holder.branch)
            .set(DEPOSIT_ACCOUNT.ACCOUNT_NUMBER, "${holder.marker}-$family")
            .set(DEPOSIT_ACCOUNT.STATUS, "OPEN")
            .set(DEPOSIT_ACCOUNT.OPENED_ON, holder.today)
            .set(DEPOSIT_ACCOUNT.CREATED_AT, now)
            .set(DEPOSIT_ACCOUNT.CREATED_BY, holder.admin)
            .set(DEPOSIT_ACCOUNT.UPDATED_AT, now)
            .set(DEPOSIT_ACCOUNT.UPDATED_BY, holder.admin)
            .returning(DEPOSIT_ACCOUNT.ID)
            .fetchSingle()
            .id!!

    private fun movement(
        holder: ShareAccountSeeder.Holder,
        account: UUID,
        family: String,
    ): UUID {
        val movement =
            dsl
                .insertInto(DEPOSIT_MOVEMENT)
                .set(DEPOSIT_MOVEMENT.ORGANISATION_ID, holder.organisation)
                .set(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID, account)
                .set(DEPOSIT_MOVEMENT.DEPOSIT_FAMILY, family)
                .set(DEPOSIT_MOVEMENT.MOVEMENT_TYPE, "CREDIT")
                .set(DEPOSIT_MOVEMENT.AMOUNT, AMOUNT)
                .set(DEPOSIT_MOVEMENT.VALUE_DATE, holder.today)
                .set(DEPOSIT_MOVEMENT.SOURCE_REFERENCE, "seg")
                .set(DEPOSIT_MOVEMENT.JOURNAL_ENTRY_ID, holder.journal)
                .set(DEPOSIT_MOVEMENT.CREATED_AT, now)
                .set(DEPOSIT_MOVEMENT.CREATED_BY, holder.admin)
                .returning(DEPOSIT_MOVEMENT.ID)
                .fetchSingle()
                .id!!
        dsl
            .insertInto(DEPOSIT_BALANCE)
            .set(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID, account)
            .set(DEPOSIT_BALANCE.ORGANISATION_ID, holder.organisation)
            .set(DEPOSIT_BALANCE.LEDGER_BALANCE, AMOUNT)
            .set(DEPOSIT_BALANCE.ACCRUED_INTEREST, BigDecimal.ZERO)
            .set(DEPOSIT_BALANCE.LAST_MOVEMENT_ID, movement)
            .set(DEPOSIT_BALANCE.CREATED_AT, now)
            .set(DEPOSIT_BALANCE.UPDATED_AT, now)
            .execute()
        return movement
    }

    /** A term of [account], which behaves like any other account once the term [status] ENDED. */
    private fun term(
        holder: ShareAccountSeeder.Holder,
        account: UUID,
        version: UUID,
        status: String = "ENDED",
    ): UUID =
        dsl
            .insertInto(DEPOSIT_TERM)
            .set(DEPOSIT_TERM.ORGANISATION_ID, holder.organisation)
            .set(DEPOSIT_TERM.DEPOSIT_ACCOUNT_ID, account)
            .set(DEPOSIT_TERM.DEPOSIT_FAMILY, "FOSA")
            .set(DEPOSIT_TERM.DEPOSIT_PRODUCT_VERSION_ID, version)
            .set(DEPOSIT_TERM.PRINCIPAL, AMOUNT)
            .set(DEPOSIT_TERM.RATE_PERCENT, BigDecimal.TEN)
            .set(DEPOSIT_TERM.DAY_COUNT, "ACTUAL_365")
            .set(DEPOSIT_TERM.EARLY_INTEREST_PERCENT, BigDecimal.TEN)
            .set(DEPOSIT_TERM.TERM_MONTHS, 1)
            .set(DEPOSIT_TERM.PLACED_ON, holder.today.minusMonths(1))
            .set(DEPOSIT_TERM.MATURES_ON, holder.today)
            .set(DEPOSIT_TERM.INSTRUCTION, "PAY_OUT")
            .set(DEPOSIT_TERM.STATUS, status)
            .set(DEPOSIT_TERM.ENDED_ON, holder.today.takeIf { status == "ENDED" })
            .set(DEPOSIT_TERM.CREATED_AT, now)
            .set(DEPOSIT_TERM.UPDATED_AT, now)
            .returning(DEPOSIT_TERM.ID)
            .fetchSingle()
            .id!!

    /** Money of [account] that its member announced they will take out. */
    private fun notice(
        holder: ShareAccountSeeder.Holder,
        account: UUID,
    ): UUID =
        dsl
            .insertInto(SAVINGS_WITHDRAWAL)
            .set(SAVINGS_WITHDRAWAL.ORGANISATION_ID, holder.organisation)
            .set(SAVINGS_WITHDRAWAL.DEPOSIT_ACCOUNT_ID, account)
            .set(SAVINGS_WITHDRAWAL.DEPOSIT_FAMILY, "FOSA")
            .set(SAVINGS_WITHDRAWAL.AMOUNT, BigDecimal.ONE)
            .set(SAVINGS_WITHDRAWAL.STATUS, "NOTICE")
            .set(SAVINGS_WITHDRAWAL.NOTICE_GIVEN_ON, holder.today)
            .set(SAVINGS_WITHDRAWAL.AVAILABLE_ON, holder.today)
            .set(SAVINGS_WITHDRAWAL.CREATED_AT, now)
            .set(SAVINGS_WITHDRAWAL.CREATED_BY, holder.admin)
            .set(SAVINGS_WITHDRAWAL.UPDATED_AT, now)
            .returning(SAVINGS_WITHDRAWAL.ID)
            .fetchSingle()
            .id!!

    /** What the member of [account] asked to have paid to them each month. */
    private fun instruction(
        holder: ShareAccountSeeder.Holder,
        account: UUID,
    ): UUID =
        dsl
            .insertInto(STANDING_INSTRUCTION)
            .set(STANDING_INSTRUCTION.ORGANISATION_ID, holder.organisation)
            .set(STANDING_INSTRUCTION.FROM_ACCOUNT_ID, account)
            .set(STANDING_INSTRUCTION.DEPOSIT_FAMILY, "FOSA")
            .set(STANDING_INSTRUCTION.KIND, "FIXED_AMOUNT")
            .set(STANDING_INSTRUCTION.AMOUNT, BigDecimal.ONE)
            .set(STANDING_INSTRUCTION.TARGET_TYPE, "PAYOUT")
            .set(STANDING_INSTRUCTION.FREQUENCY, "MONTHLY")
            .set(STANDING_INSTRUCTION.GIVEN_ON, holder.today.minusMonths(1))
            .set(STANDING_INSTRUCTION.STARTS_ON, holder.today)
            .set(STANDING_INSTRUCTION.NEXT_RUN_ON, holder.today.plusMonths(1))
            .set(STANDING_INSTRUCTION.RETRIES, 0)
            .set(STANDING_INSTRUCTION.STATUS, "ACTIVE")
            .set(STANDING_INSTRUCTION.CREATED_AT, now)
            .set(STANDING_INSTRUCTION.CREATED_BY, holder.admin)
            .set(STANDING_INSTRUCTION.UPDATED_AT, now)
            .returning(STANDING_INSTRUCTION.ID)
            .fetchSingle()
            .id!!

    private fun instructionRun(
        holder: ShareAccountSeeder.Holder,
        instruction: UUID,
    ): UUID =
        dsl
            .insertInto(STANDING_INSTRUCTION_RUN)
            .set(STANDING_INSTRUCTION_RUN.ORGANISATION_ID, holder.organisation)
            .set(STANDING_INSTRUCTION_RUN.STANDING_INSTRUCTION_ID, instruction)
            .set(STANDING_INSTRUCTION_RUN.DUE_ON, holder.today)
            .set(STANDING_INSTRUCTION_RUN.STATUS, "NOTHING_DUE")
            .set(STANDING_INSTRUCTION_RUN.ATTEMPTS, 1)
            .set(STANDING_INSTRUCTION_RUN.ATTEMPTED_ON, holder.today)
            .set(STANDING_INSTRUCTION_RUN.CREATED_AT, now)
            .set(STANDING_INSTRUCTION_RUN.UPDATED_AT, now)
            .returning(STANDING_INSTRUCTION_RUN.ID)
            .fetchSingle()
            .id!!

    /** A year's interest that waits for a decision, of which [account] gets one share. */
    private fun unclaimed(
        holder: ShareAccountSeeder.Holder,
        account: UUID,
    ): UUID =
        dsl
            .insertInto(UNCLAIMED_ASSET_CASE)
            .set(UNCLAIMED_ASSET_CASE.ORGANISATION_ID, holder.organisation)
            .set(UNCLAIMED_ASSET_CASE.DEPOSIT_ACCOUNT_ID, account)
            .set(UNCLAIMED_ASSET_CASE.DEPOSIT_FAMILY, "FOSA")
            .set(UNCLAIMED_ASSET_CASE.ASSET_CLASS, "SAVINGS")
            .set(UNCLAIMED_ASSET_CASE.PRESUMED_ON, holder.today)
            .set(
                UNCLAIMED_ASSET_CASE.PACK_VERSION_ID,
                dsl
                    .select(REGULATORY_PACK_VERSION.ID)
                    .from(REGULATORY_PACK_VERSION)
                    .orderBy(REGULATORY_PACK_VERSION.ID)
                    .limit(1)
                    .fetchSingle()
                    .value1(),
            ).set(UNCLAIMED_ASSET_CASE.DESTINATION, "AUTHORITY")
            .set(UNCLAIMED_ASSET_CASE.NOTICE_DAYS, 1)
            .set(UNCLAIMED_ASSET_CASE.NEEDS_GENERAL_MEETING, true)
            .set(UNCLAIMED_ASSET_CASE.STATUS, "OPEN")
            .set(UNCLAIMED_ASSET_CASE.CREATED_AT, now)
            .set(UNCLAIMED_ASSET_CASE.UPDATED_AT, now)
            .returning(UNCLAIMED_ASSET_CASE.ID)
            .fetchSingle()
            .id!!

    private fun declaration(
        holder: ShareAccountSeeder.Holder,
        products: Map<ResourceKind, UUID>,
        account: UUID,
    ): UUID {
        val declaration =
            dsl
                .insertInto(REBATE_DECLARATION)
                .set(REBATE_DECLARATION.ORGANISATION_ID, holder.organisation)
                .set(REBATE_DECLARATION.KIND, "YEAR")
                .set(
                    REBATE_DECLARATION.DEPOSIT_PRODUCT_ID,
                    products.getValue(ResourceKind.BOSA_PRODUCT),
                ).set(REBATE_DECLARATION.DEPOSIT_FAMILY, "BOSA")
                .set(
                    REBATE_DECLARATION.FISCAL_YEAR_ID,
                    products.getValue(ResourceKind.FISCAL_YEAR),
                ).set(REBATE_DECLARATION.YEAR_START_DATE, holder.today.withDayOfYear(1))
                .set(REBATE_DECLARATION.YEAR_END_DATE, holder.today)
                .set(REBATE_DECLARATION.RATE_PERCENT, BigDecimal.TEN)
                .set(REBATE_DECLARATION.BASIS, "YEAR_END_BALANCE")
                .set(REBATE_DECLARATION.INTEREST_SOURCE, "EXPENSE")
                .set(REBATE_DECLARATION.STATUS, "PENDING")
                .set(REBATE_DECLARATION.TOTAL_GROSS, BigDecimal.ONE)
                .set(REBATE_DECLARATION.DECLARED_BY, holder.admin)
                .set(REBATE_DECLARATION.DECLARED_AT, now)
                .set(REBATE_DECLARATION.CREATED_AT, now)
                .set(REBATE_DECLARATION.UPDATED_AT, now)
                .returning(REBATE_DECLARATION.ID)
                .fetchSingle()
                .id!!
        val share =
            dsl
                .insertInto(REBATE_ALLOCATION)
                .set(REBATE_ALLOCATION.ORGANISATION_ID, holder.organisation)
                .set(REBATE_ALLOCATION.REBATE_DECLARATION_ID, declaration)
                .set(REBATE_ALLOCATION.DEPOSIT_ACCOUNT_ID, account)
                .set(REBATE_ALLOCATION.BASIS_AMOUNT, BigDecimal.TEN)
                .set(REBATE_ALLOCATION.GROSS, BigDecimal.ONE)
                .set(REBATE_ALLOCATION.CREATED_AT, now)
                .set(REBATE_ALLOCATION.UPDATED_AT, now)
                .returning(REBATE_ALLOCATION.ID)
                .fetchSingle()
                .id!!
        paymentCameBack(holder, share)
        return declaration
    }

    /** A payment of [share] that did not reach the member. */
    private fun paymentCameBack(
        holder: ShareAccountSeeder.Holder,
        share: UUID,
    ) {
        dsl
            .insertInto(REBATE_PAYMENT_RETURN)
            .set(REBATE_PAYMENT_RETURN.ORGANISATION_ID, holder.organisation)
            .set(REBATE_PAYMENT_RETURN.REBATE_ALLOCATION_ID, share)
            .set(REBATE_PAYMENT_RETURN.PAYMENT_JOURNAL_ID, holder.journal)
            .set(REBATE_PAYMENT_RETURN.PAID_ON, holder.today)
            .set(REBATE_PAYMENT_RETURN.REVERSAL_JOURNAL_ID, holder.journal)
            .set(REBATE_PAYMENT_RETURN.RETURNED_ON, holder.today)
            .set(REBATE_PAYMENT_RETURN.CREATED_AT, now)
            .set(REBATE_PAYMENT_RETURN.UPDATED_AT, now)
            .execute()
    }

    private fun chargeRun(
        holder: ShareAccountSeeder.Holder,
        product: UUID,
    ) {
        dsl
            .insertInto(DEPOSIT_CHARGE_RUN)
            .set(DEPOSIT_CHARGE_RUN.ORGANISATION_ID, holder.organisation)
            .set(DEPOSIT_CHARGE_RUN.DEPOSIT_PRODUCT_ID, product)
            .set(DEPOSIT_CHARGE_RUN.BRANCH_ID, holder.branch)
            .set(DEPOSIT_CHARGE_RUN.KIND, "MONTHLY")
            .set(DEPOSIT_CHARGE_RUN.CHARGE_MONTH, holder.today.withDayOfMonth(1))
            .set(DEPOSIT_CHARGE_RUN.STATUS, "DONE")
            .set(DEPOSIT_CHARGE_RUN.CREATED_AT, now)
            .set(DEPOSIT_CHARGE_RUN.UPDATED_AT, now)
            .execute()
    }

    /** A day on which nothing was earned, so that nothing had to be posted. */
    private fun interestRun(
        holder: ShareAccountSeeder.Holder,
        product: UUID,
    ): UUID =
        dsl
            .insertInto(INTEREST_ACCRUAL_RUN)
            .set(INTEREST_ACCRUAL_RUN.ORGANISATION_ID, holder.organisation)
            .set(INTEREST_ACCRUAL_RUN.DEPOSIT_PRODUCT_ID, product)
            .set(INTEREST_ACCRUAL_RUN.BRANCH_ID, holder.branch)
            .set(INTEREST_ACCRUAL_RUN.ACCRUED_ON, holder.today.minusDays(1))
            .set(INTEREST_ACCRUAL_RUN.STATUS, "POSTED")
            .set(INTEREST_ACCRUAL_RUN.CARRIED_IN, BigDecimal.ZERO)
            .set(INTEREST_ACCRUAL_RUN.CARRIED_OUT, BigDecimal.ZERO)
            .set(INTEREST_ACCRUAL_RUN.CREATED_AT, now)
            .set(INTEREST_ACCRUAL_RUN.UPDATED_AT, now)
            .returning(INTEREST_ACCRUAL_RUN.ID)
            .fetchSingle()
            .id!!

    private fun plan(
        holder: ShareAccountSeeder.Holder,
        account: UUID,
    ): UUID =
        dsl
            .insertInto(DEPOSIT_CONTRIBUTION_PLAN)
            .set(DEPOSIT_CONTRIBUTION_PLAN.ORGANISATION_ID, holder.organisation)
            .set(DEPOSIT_CONTRIBUTION_PLAN.DEPOSIT_ACCOUNT_ID, account)
            .set(DEPOSIT_CONTRIBUTION_PLAN.DEPOSIT_FAMILY, "BOSA")
            .set(DEPOSIT_CONTRIBUTION_PLAN.MONTHLY_AMOUNT, AMOUNT)
            .set(DEPOSIT_CONTRIBUTION_PLAN.EFFECTIVE_FROM, holder.today.withDayOfMonth(1))
            .set(DEPOSIT_CONTRIBUTION_PLAN.CREATED_AT, now)
            .set(DEPOSIT_CONTRIBUTION_PLAN.CREATED_BY, holder.admin)
            .returning(DEPOSIT_CONTRIBUTION_PLAN.ID)
            .fetchSingle()
            .id!!

    private fun hold(
        holder: ShareAccountSeeder.Holder,
        account: UUID,
    ): UUID =
        dsl
            .insertInto(DEPOSIT_HOLD)
            .set(DEPOSIT_HOLD.ORGANISATION_ID, holder.organisation)
            .set(DEPOSIT_HOLD.DEPOSIT_ACCOUNT_ID, account)
            .set(DEPOSIT_HOLD.HOLD_KIND, "LEGAL")
            .set(DEPOSIT_HOLD.AMOUNT, BigDecimal.TEN)
            .set(DEPOSIT_HOLD.OBLIGATION_REFERENCE, holder.marker)
            .set(DEPOSIT_HOLD.STATUS, "ACTIVE")
            .set(DEPOSIT_HOLD.CREATED_AT, now)
            .set(DEPOSIT_HOLD.CREATED_BY, holder.admin)
            .set(DEPOSIT_HOLD.UPDATED_AT, now)
            .returning(DEPOSIT_HOLD.ID)
            .fetchSingle()
            .id!!

    private fun request(
        holder: ShareAccountSeeder.Holder,
        account: UUID,
    ): UUID =
        dsl
            .insertInto(DEPOSIT_ACCOUNT_REQUEST)
            .set(DEPOSIT_ACCOUNT_REQUEST.ORGANISATION_ID, holder.organisation)
            .set(DEPOSIT_ACCOUNT_REQUEST.DEPOSIT_ACCOUNT_ID, account)
            .set(DEPOSIT_ACCOUNT_REQUEST.KIND, "FREEZE")
            .set(DEPOSIT_ACCOUNT_REQUEST.STATUS, "PENDING")
            .set(DEPOSIT_ACCOUNT_REQUEST.REQUEST_REASON, holder.marker)
            .set(DEPOSIT_ACCOUNT_REQUEST.REQUESTED_BY, holder.admin)
            .set(DEPOSIT_ACCOUNT_REQUEST.REQUESTED_AT, now)
            .set(DEPOSIT_ACCOUNT_REQUEST.CREATED_AT, now)
            .set(DEPOSIT_ACCOUNT_REQUEST.UPDATED_AT, now)
            .returning(DEPOSIT_ACCOUNT_REQUEST.ID)
            .fetchSingle()
            .id!!

    /** What an exit sent from [account], which [movement] stands for. */
    private fun refund(
        holder: ShareAccountSeeder.Holder,
        account: UUID,
        movement: UUID,
        exit: UUID,
    ): UUID =
        dsl
            .insertInto(DEPOSIT_REFUND)
            .set(DEPOSIT_REFUND.ORGANISATION_ID, holder.organisation)
            .set(DEPOSIT_REFUND.DEPOSIT_ACCOUNT_ID, account)
            .set(DEPOSIT_REFUND.MEMBER_EXIT_ID, exit)
            .set(DEPOSIT_REFUND.MOVEMENT_ID, movement)
            .set(DEPOSIT_REFUND.AMOUNT, AMOUNT)
            .set(DEPOSIT_REFUND.STATUS, "SENT")
            .set(DEPOSIT_REFUND.CREATED_AT, now)
            .set(DEPOSIT_REFUND.UPDATED_AT, now)
            .returning(DEPOSIT_REFUND.ID)
            .fetchSingle()
            .id!!

    private fun offset(
        holder: ShareAccountSeeder.Holder,
        account: UUID,
    ): UUID =
        dsl
            .insertInto(DEPOSIT_OFFSET)
            .set(DEPOSIT_OFFSET.ORGANISATION_ID, holder.organisation)
            .set(DEPOSIT_OFFSET.DEPOSIT_ACCOUNT_ID, account)
            .set(DEPOSIT_OFFSET.OBLIGATION_REFERENCE, holder.marker)
            .set(DEPOSIT_OFFSET.REQUESTED_AMOUNT, BigDecimal.ONE)
            .set(DEPOSIT_OFFSET.NOTICE_GIVEN_ON, holder.today)
            .set(DEPOSIT_OFFSET.STATUS, "PENDING")
            .set(DEPOSIT_OFFSET.REQUEST_REASON, holder.marker)
            .set(DEPOSIT_OFFSET.REQUESTED_BY, holder.admin)
            .set(DEPOSIT_OFFSET.REQUESTED_AT, now)
            .set(DEPOSIT_OFFSET.CREATED_AT, now)
            .set(DEPOSIT_OFFSET.UPDATED_AT, now)
            .returning(DEPOSIT_OFFSET.ID)
            .fetchSingle()
            .id!!

    private companion object {
        val AMOUNT = BigDecimal("1000")
    }
}
