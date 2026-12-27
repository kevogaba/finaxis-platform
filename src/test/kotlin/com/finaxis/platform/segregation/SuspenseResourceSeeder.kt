package com.finaxis.platform.segregation

import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.jooq.tables.references.SUSPENSE_ITEM
import com.finaxis.platform.jooq.tables.references.SUSPENSE_RESOLUTION
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Plants money that nobody recognises (#577): a receipt without a member, its open item, and a
 * request to give it to one that waits for its second person.
 */
internal class SuspenseResourceSeeder(
    private val dsl: DSLContext,
) {
    /** The item and its request of [organisation], over what is already [seeded]. */
    fun seed(
        organisation: UUID,
        admin: UUID,
        marker: String,
        seeded: Map<ResourceKind, UUID>,
    ): Map<ResourceKind, UUID> {
        val item = item(organisation, admin, receipt(organisation, admin, seeded), seeded)
        return mapOf(
            ResourceKind.SUSPENSE_ITEM to item,
            ResourceKind.SUSPENSE_RESOLUTION to
                resolution(organisation, admin, marker, item, seeded),
        )
    }

    private fun receipt(
        organisation: UUID,
        admin: UUID,
        seeded: Map<ResourceKind, UUID>,
    ): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(RECEIPT)
            .set(RECEIPT.ORGANISATION_ID, organisation)
            .set(RECEIPT.RECEIPT_NUMBER, "R00000002")
            .set(RECEIPT.CHANNEL, "BANK")
            .set(RECEIPT.BRANCH_ID, seeded.getValue(ResourceKind.BRANCH))
            .set(RECEIPT.SETTLEMENT_ACCOUNT_ID, seeded.getValue(ResourceKind.SETTLEMENT_ACCOUNT))
            .set(RECEIPT.AMOUNT, BigDecimal.TEN)
            .set(RECEIPT.CURRENCY_CODE, "KES")
            .set(RECEIPT.BUSINESS_DATE, now.toLocalDate())
            .set(RECEIPT.VALUE_DATE, now.toLocalDate())
            .set(RECEIPT.EXTERNAL_REFERENCE, "SEG-UNKNOWN")
            .set(RECEIPT.SOURCE, "CAPTURED")
            .set(RECEIPT.STATUS, "IN_SUSPENSE")
            .set(RECEIPT.SETTLEMENT_JOURNAL_ID, seeded.getValue(ResourceKind.JOURNAL))
            .set(RECEIPT.CREATED_AT, now)
            .set(RECEIPT.CREATED_BY, admin)
            .set(RECEIPT.UPDATED_AT, now)
            .returning(RECEIPT.ID)
            .fetchSingle()
            .id!!
    }

    private fun item(
        organisation: UUID,
        admin: UUID,
        receipt: UUID,
        seeded: Map<ResourceKind, UUID>,
    ): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(SUSPENSE_ITEM)
            .set(SUSPENSE_ITEM.ORGANISATION_ID, organisation)
            .set(SUSPENSE_ITEM.RECEIPT_ID, receipt)
            .set(SUSPENSE_ITEM.BRANCH_ID, seeded.getValue(ResourceKind.BRANCH))
            .set(SUSPENSE_ITEM.AMOUNT, BigDecimal.TEN)
            .set(SUSPENSE_ITEM.CURRENCY_CODE, "KES")
            .set(SUSPENSE_ITEM.STATUS, "OPEN")
            .set(SUSPENSE_ITEM.OPENED_ON, now.toLocalDate())
            .set(SUSPENSE_ITEM.OPENING_JOURNAL_ID, seeded.getValue(ResourceKind.JOURNAL))
            .set(SUSPENSE_ITEM.CREATED_AT, now)
            .set(SUSPENSE_ITEM.CREATED_BY, admin)
            .set(SUSPENSE_ITEM.UPDATED_AT, now)
            .returning(SUSPENSE_ITEM.ID)
            .fetchSingle()
            .id!!
    }

    private fun resolution(
        organisation: UUID,
        admin: UUID,
        marker: String,
        item: UUID,
        seeded: Map<ResourceKind, UUID>,
    ): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(SUSPENSE_RESOLUTION)
            .set(SUSPENSE_RESOLUTION.ORGANISATION_ID, organisation)
            .set(SUSPENSE_RESOLUTION.SUSPENSE_ITEM_ID, item)
            .set(SUSPENSE_RESOLUTION.KIND, "IDENTIFY")
            .set(SUSPENSE_RESOLUTION.MEMBER_ID, seeded.getValue(ResourceKind.CHANGED_MEMBER))
            .set(SUSPENSE_RESOLUTION.REQUEST_REASON, marker)
            .set(SUSPENSE_RESOLUTION.STATUS, "PENDING")
            .set(SUSPENSE_RESOLUTION.PROPOSED_BY, admin)
            .set(SUSPENSE_RESOLUTION.PROPOSED_AT, now)
            .set(SUSPENSE_RESOLUTION.CREATED_AT, now)
            .set(SUSPENSE_RESOLUTION.UPDATED_AT, now)
            .returning(SUSPENSE_RESOLUTION.ID)
            .fetchSingle()
            .id!!
    }
}
