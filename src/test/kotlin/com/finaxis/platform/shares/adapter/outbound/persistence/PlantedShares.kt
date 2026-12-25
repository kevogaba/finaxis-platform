package com.finaxis.platform.shares.adapter.outbound.persistence

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/*
 * Rows of the share sub-ledger for the conformance suites, which need dates and amounts the
 * service would refuse. The table owner writes them with the foreign keys off.
 */

/** Plants an account of a product of its own; its number is a fresh one. */
internal fun DSLContext.plantAccount(
    organisation: UUID,
    branch: UUID,
    currency: String,
): UUID {
    val now = OffsetDateTime.now()
    val code = "P" + uuidV7().toString().takeLast(12).uppercase()
    val product =
        insertInto(SHARE_PRODUCT)
            .set(SHARE_PRODUCT.ORGANISATION_ID, organisation)
            .set(SHARE_PRODUCT.CODE, code)
            .set(SHARE_PRODUCT.NAME, "Shares in $currency")
            .set(SHARE_PRODUCT.SHARE_CLASS, "VOLUNTARY")
            .set(SHARE_PRODUCT.CURRENCY_CODE, currency)
            .set(SHARE_PRODUCT.CREATED_AT, now)
            .set(SHARE_PRODUCT.UPDATED_AT, now)
            .returning(SHARE_PRODUCT.ID)
            .fetchSingle()
            .id!!
    return insertInto(SHARE_ACCOUNT)
        .set(SHARE_ACCOUNT.ORGANISATION_ID, organisation)
        .set(SHARE_ACCOUNT.MEMBER_ID, uuidV7())
        .set(SHARE_ACCOUNT.SHARE_PRODUCT_ID, product)
        .set(SHARE_ACCOUNT.BRANCH_ID, branch)
        .set(SHARE_ACCOUNT.ACCOUNT_NUMBER, "M-$code")
        .set(SHARE_ACCOUNT.STATUS, "OPEN")
        .set(SHARE_ACCOUNT.OPENED_ON, LocalDate.of(2026, 8, 10))
        .set(SHARE_ACCOUNT.CREATED_AT, now)
        .set(SHARE_ACCOUNT.UPDATED_AT, now)
        .returning(SHARE_ACCOUNT.ID)
        .fetchSingle()
        .id!!
}

/** Plants a movement of [amount], signed as the module signs it, with no journal behind it. */
internal fun DSLContext.plantMovement(
    organisation: UUID,
    account: UUID,
    date: LocalDate,
    amount: BigDecimal,
) {
    val type = if (amount.signum() > 0) "CONTRIBUTION" else "REFUND"
    insertInto(SHARE_MOVEMENT)
        .set(SHARE_MOVEMENT.ORGANISATION_ID, organisation)
        .set(SHARE_MOVEMENT.SHARE_ACCOUNT_ID, account)
        .set(SHARE_MOVEMENT.MOVEMENT_TYPE, type)
        .set(SHARE_MOVEMENT.AMOUNT, amount)
        .set(SHARE_MOVEMENT.VALUE_DATE, date)
        .set(SHARE_MOVEMENT.SOURCE_REFERENCE, "planted-${uuidV7()}")
        .set(SHARE_MOVEMENT.JOURNAL_ENTRY_ID, uuidV7())
        .set(SHARE_MOVEMENT.CREATED_AT, OffsetDateTime.now())
        .execute()
}
