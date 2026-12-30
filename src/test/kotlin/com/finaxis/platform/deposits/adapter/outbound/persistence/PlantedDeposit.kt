package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/*
 * Rows of the deposit sub-ledgers for the conformance suites, which need dates and amounts the
 * services would refuse. The table owner writes them with the foreign keys off.
 */

/** Where a planted row belongs: any tenant and branch, and the [family] it is written for. */
internal data class PlantedDeposit(
    val organisation: UUID,
    val branch: UUID,
    val family: String,
)

/** Plants an account of a product of its own; its number is a fresh one. */
internal fun DSLContext.plantAccount(
    planted: PlantedDeposit,
    currency: String,
): UUID {
    val now = OffsetDateTime.now()
    val code = "P" + uuidV7().toString().takeLast(12).uppercase()
    val type = if (planted.family == "BOSA") "MEMBER_DEPOSIT" else "ORDINARY"
    val product =
        insertInto(DEPOSIT_PRODUCT)
            .set(DEPOSIT_PRODUCT.ORGANISATION_ID, planted.organisation)
            .set(DEPOSIT_PRODUCT.CODE, code)
            .set(DEPOSIT_PRODUCT.NAME, "Deposits in $currency")
            .set(DEPOSIT_PRODUCT.DEPOSIT_FAMILY, planted.family)
            .set(DEPOSIT_PRODUCT.PRODUCT_TYPE, type)
            .set(DEPOSIT_PRODUCT.CURRENCY_CODE, currency)
            .set(DEPOSIT_PRODUCT.CREATED_AT, now)
            .set(DEPOSIT_PRODUCT.UPDATED_AT, now)
            .returning(DEPOSIT_PRODUCT.ID)
            .fetchSingle()
            .id!!
    return insertInto(DEPOSIT_ACCOUNT)
        .set(DEPOSIT_ACCOUNT.ORGANISATION_ID, planted.organisation)
        .set(DEPOSIT_ACCOUNT.MEMBER_ID, uuidV7())
        .set(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID, product)
        .set(DEPOSIT_ACCOUNT.DEPOSIT_FAMILY, planted.family)
        .set(DEPOSIT_ACCOUNT.BRANCH_ID, planted.branch)
        .set(DEPOSIT_ACCOUNT.ACCOUNT_NUMBER, "M-$code")
        .set(DEPOSIT_ACCOUNT.STATUS, "OPEN")
        .set(DEPOSIT_ACCOUNT.OPENED_ON, LocalDate.of(2026, 8, 10))
        .set(DEPOSIT_ACCOUNT.CREATED_AT, now)
        .set(DEPOSIT_ACCOUNT.UPDATED_AT, now)
        .returning(DEPOSIT_ACCOUNT.ID)
        .fetchSingle()
        .id!!
}

/** Plants a movement of [amount], signed as the module signs it, with no journal behind it. */
internal fun DSLContext.plantMovement(
    planted: PlantedDeposit,
    account: UUID,
    date: LocalDate,
    amount: BigDecimal,
) {
    insertInto(DEPOSIT_MOVEMENT)
        .set(DEPOSIT_MOVEMENT.ORGANISATION_ID, planted.organisation)
        .set(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID, account)
        .set(DEPOSIT_MOVEMENT.DEPOSIT_FAMILY, planted.family)
        .set(
            DEPOSIT_MOVEMENT.MOVEMENT_TYPE,
            if (amount.signum() > 0) "CREDIT" else "OFFSET",
        ).set(DEPOSIT_MOVEMENT.AMOUNT, amount)
        .set(DEPOSIT_MOVEMENT.VALUE_DATE, date)
        .set(DEPOSIT_MOVEMENT.SOURCE_REFERENCE, "planted-${uuidV7()}")
        .set(DEPOSIT_MOVEMENT.JOURNAL_ENTRY_ID, uuidV7())
        .set(DEPOSIT_MOVEMENT.CREATED_AT, OffsetDateTime.now())
        .execute()
}
