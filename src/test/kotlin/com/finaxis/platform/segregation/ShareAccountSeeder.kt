package com.finaxis.platform.segregation

import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_BALANCE
import com.finaxis.platform.jooq.tables.references.SHARE_CAPITAL_TOTAL
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.jooq.tables.references.SHARE_OFFSET
import com.finaxis.platform.jooq.tables.references.SHARE_OPENING_LINE
import com.finaxis.platform.jooq.tables.references.SHARE_REVERSAL
import com.finaxis.platform.jooq.tables.references.SHARE_TRANSFER
import org.jooq.DSLContext
import org.jooq.JSONB
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Plants a tenant's share account with one contribution, a PENDING reversal of it (#554), a
 * PENDING transfer (#556) and a PENDING offset (#558) as rows, for the reason
 * [ShareResourceSeeder] gives, and what the account opens with in the tenant's draft opening batch
 * (#557). The contribution borrows the tenant's seeded journal, which is all its foreign key asks.
 */
internal class ShareAccountSeeder(
    private val dsl: DSLContext,
) {
    /** The tenant, the member who holds the shares and what the rows point at. */
    data class Holder(
        val organisation: UUID,
        val admin: UUID,
        val marker: String,
        val member: UUID,
        val receiver: UUID,
        val branch: UUID,
        val journal: UUID,
        val openingBatch: UUID,
        /** The tenant's business date, which the probes ask for. */
        val today: LocalDate,
    )

    private val now: OffsetDateTime = OffsetDateTime.now()

    /** The account of [holder] in [product], its movement and the requests. */
    fun seed(
        holder: Holder,
        product: UUID,
    ): Map<ResourceKind, UUID> {
        val account = account(holder, product)
        val movement = movement(holder, account)
        balances(holder, account, movement)
        openingLine(holder, account)
        return mapOf(
            ResourceKind.SHARE_ACCOUNT to account,
            ResourceKind.SHARE_MOVEMENT to movement,
            ResourceKind.SHARE_REVERSAL to reversal(holder, movement),
            ResourceKind.SHARE_TRANSFER to transfer(holder, account),
            ResourceKind.SHARE_OFFSET to offset(holder, account),
        )
    }

    /** An account of [holder] in [product] that holds nothing (#561). */
    fun seedEmpty(
        holder: Holder,
        product: UUID,
    ): UUID {
        val account = account(holder, product)
        dsl
            .insertInto(SHARE_BALANCE)
            .set(SHARE_BALANCE.SHARE_ACCOUNT_ID, account)
            .set(SHARE_BALANCE.ORGANISATION_ID, holder.organisation)
            .set(SHARE_BALANCE.PAID_AMOUNT, BigDecimal.ZERO)
            .set(SHARE_BALANCE.CREATED_AT, now)
            .set(SHARE_BALANCE.UPDATED_AT, now)
            .execute()
        return account
    }

    /** A line of the tenant's draft opening batch (#557). */
    private fun openingLine(
        holder: Holder,
        account: UUID,
    ) {
        dsl
            .insertInto(SHARE_OPENING_LINE)
            .set(SHARE_OPENING_LINE.ORGANISATION_ID, holder.organisation)
            .set(SHARE_OPENING_LINE.OPENING_BALANCE_BATCH_ID, holder.openingBatch)
            .set(SHARE_OPENING_LINE.SHARE_ACCOUNT_ID, account)
            .set(SHARE_OPENING_LINE.AMOUNT, AMOUNT)
            .set(SHARE_OPENING_LINE.CREATED_AT, now)
            .set(SHARE_OPENING_LINE.CREATED_BY, holder.admin)
            .set(SHARE_OPENING_LINE.UPDATED_AT, now)
            .set(SHARE_OPENING_LINE.UPDATED_BY, holder.admin)
            .execute()
    }

    private fun account(
        holder: Holder,
        product: UUID,
    ): UUID =
        dsl
            .insertInto(SHARE_ACCOUNT)
            .set(SHARE_ACCOUNT.ORGANISATION_ID, holder.organisation)
            .set(SHARE_ACCOUNT.MEMBER_ID, holder.member)
            .set(SHARE_ACCOUNT.SHARE_PRODUCT_ID, product)
            .set(SHARE_ACCOUNT.BRANCH_ID, holder.branch)
            .set(SHARE_ACCOUNT.ACCOUNT_NUMBER, "${holder.marker}-SEG")
            .set(SHARE_ACCOUNT.STATUS, "OPEN")
            .set(SHARE_ACCOUNT.OPENED_ON, holder.today)
            .set(SHARE_ACCOUNT.CREATED_AT, now)
            .set(SHARE_ACCOUNT.CREATED_BY, holder.admin)
            .set(SHARE_ACCOUNT.UPDATED_AT, now)
            .set(SHARE_ACCOUNT.UPDATED_BY, holder.admin)
            .returning(SHARE_ACCOUNT.ID)
            .fetchSingle()
            .id!!

    private fun movement(
        holder: Holder,
        account: UUID,
    ): UUID =
        dsl
            .insertInto(SHARE_MOVEMENT)
            .set(SHARE_MOVEMENT.ORGANISATION_ID, holder.organisation)
            .set(SHARE_MOVEMENT.SHARE_ACCOUNT_ID, account)
            .set(SHARE_MOVEMENT.MOVEMENT_TYPE, "CONTRIBUTION")
            .set(SHARE_MOVEMENT.AMOUNT, AMOUNT)
            .set(SHARE_MOVEMENT.VALUE_DATE, holder.today)
            .set(SHARE_MOVEMENT.SOURCE_REFERENCE, holder.marker)
            .set(SHARE_MOVEMENT.JOURNAL_ENTRY_ID, holder.journal)
            .set(SHARE_MOVEMENT.CREATED_AT, now)
            .set(SHARE_MOVEMENT.CREATED_BY, holder.admin)
            .returning(SHARE_MOVEMENT.ID)
            .fetchSingle()
            .id!!

    private fun balances(
        holder: Holder,
        account: UUID,
        movement: UUID,
    ) {
        dsl
            .insertInto(SHARE_BALANCE)
            .set(SHARE_BALANCE.SHARE_ACCOUNT_ID, account)
            .set(SHARE_BALANCE.ORGANISATION_ID, holder.organisation)
            .set(SHARE_BALANCE.PAID_AMOUNT, AMOUNT)
            .set(SHARE_BALANCE.LAST_MOVEMENT_ON, holder.today)
            .set(SHARE_BALANCE.LAST_MOVEMENT_ID, movement)
            .set(SHARE_BALANCE.CREATED_AT, now)
            .set(SHARE_BALANCE.UPDATED_AT, now)
            .execute()
        dsl
            .insertInto(SHARE_CAPITAL_TOTAL)
            .set(SHARE_CAPITAL_TOTAL.ORGANISATION_ID, holder.organisation)
            .set(SHARE_CAPITAL_TOTAL.CURRENCY_CODE, "KES")
            .set(SHARE_CAPITAL_TOTAL.PAID_AMOUNT, AMOUNT)
            .set(SHARE_CAPITAL_TOTAL.CREATED_AT, now)
            .set(SHARE_CAPITAL_TOTAL.UPDATED_AT, now)
            .execute()
    }

    private fun reversal(
        holder: Holder,
        movement: UUID,
    ): UUID =
        dsl
            .insertInto(SHARE_REVERSAL)
            .set(SHARE_REVERSAL.ORGANISATION_ID, holder.organisation)
            .set(SHARE_REVERSAL.SHARE_MOVEMENT_ID, movement)
            .set(SHARE_REVERSAL.STATUS, "PENDING")
            .set(SHARE_REVERSAL.REQUEST_REASON, "Segregation ${holder.marker}")
            .set(SHARE_REVERSAL.PROPOSED_BY, holder.admin)
            .set(SHARE_REVERSAL.PROPOSED_AT, now)
            .set(SHARE_REVERSAL.CREATED_AT, now)
            .set(SHARE_REVERSAL.CREATED_BY, holder.admin)
            .set(SHARE_REVERSAL.UPDATED_AT, now)
            .set(SHARE_REVERSAL.UPDATED_BY, holder.admin)
            .returning(SHARE_REVERSAL.ID)
            .fetchSingle()
            .id!!

    private fun offset(
        holder: Holder,
        account: UUID,
    ): UUID =
        dsl
            .insertInto(SHARE_OFFSET)
            .set(SHARE_OFFSET.ORGANISATION_ID, holder.organisation)
            .set(SHARE_OFFSET.SHARE_ACCOUNT_ID, account)
            .set(SHARE_OFFSET.OFFSET_KIND, "DEFAULT_SEIZURE")
            .set(SHARE_OFFSET.LOAN_REFERENCE, "SEG-1")
            .set(SHARE_OFFSET.AMOUNT, AMOUNT)
            .set(SHARE_OFFSET.NOTICE_GIVEN_ON, now.toLocalDate())
            .set(SHARE_OFFSET.APPROVING_OFFICERS, JSONB.jsonb("[\"${holder.admin}\"]"))
            .set(SHARE_OFFSET.STATUS, "PENDING")
            .set(SHARE_OFFSET.REQUEST_REASON, "Segregation ${holder.marker}")
            .set(SHARE_OFFSET.REQUESTED_BY, holder.admin)
            .set(SHARE_OFFSET.REQUESTED_AT, now)
            .set(SHARE_OFFSET.CREATED_AT, now)
            .set(SHARE_OFFSET.CREATED_BY, holder.admin)
            .set(SHARE_OFFSET.UPDATED_AT, now)
            .set(SHARE_OFFSET.UPDATED_BY, holder.admin)
            .returning(SHARE_OFFSET.ID)
            .fetchSingle()
            .id!!

    private fun transfer(
        holder: Holder,
        account: UUID,
    ): UUID =
        dsl
            .insertInto(SHARE_TRANSFER)
            .set(SHARE_TRANSFER.ORGANISATION_ID, holder.organisation)
            .set(SHARE_TRANSFER.FROM_ACCOUNT_ID, account)
            .set(SHARE_TRANSFER.TO_MEMBER_ID, holder.receiver)
            .set(SHARE_TRANSFER.AMOUNT, AMOUNT)
            .set(SHARE_TRANSFER.STATUS, "PENDING")
            .set(SHARE_TRANSFER.REQUEST_REASON, "Segregation ${holder.marker}")
            .set(SHARE_TRANSFER.PROPOSED_BY, holder.admin)
            .set(SHARE_TRANSFER.PROPOSED_AT, now)
            .set(SHARE_TRANSFER.CREATED_AT, now)
            .set(SHARE_TRANSFER.CREATED_BY, holder.admin)
            .set(SHARE_TRANSFER.UPDATED_AT, now)
            .set(SHARE_TRANSFER.UPDATED_BY, holder.admin)
            .returning(SHARE_TRANSFER.ID)
            .fetchSingle()
            .id!!

    private companion object {
        val AMOUNT = BigDecimal("1000")
    }
}
