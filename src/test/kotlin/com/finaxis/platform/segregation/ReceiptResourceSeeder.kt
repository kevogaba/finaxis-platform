package com.finaxis.platform.segregation

import com.finaxis.platform.jooq.tables.references.CHEQUE
import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.jooq.tables.references.RECEIPT_ALLOCATION
import com.finaxis.platform.jooq.tables.references.RECEIPT_REVERSAL
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Plants what a member paid a tenant (#573): one receipt that is all held for them, a request to
 * undo it that waits for its second person, and a cheque that waits for the bank (#580).
 */
internal class ReceiptResourceSeeder(
    private val dsl: DSLContext,
) {
    /** The receipt and its request of [organisation], over what is already [seeded]. */
    fun seed(
        organisation: UUID,
        admin: UUID,
        marker: String,
        seeded: Map<ResourceKind, UUID>,
    ): Map<ResourceKind, UUID> {
        val receipt = receipt(organisation, admin, seeded)
        val waiting = receipt(organisation, admin, seeded, cheque = true)
        held(organisation, admin, receipt, seeded)
        return mapOf(
            ResourceKind.RECEIPT to receipt,
            ResourceKind.CHEQUE to cheque(organisation, admin, waiting, seeded),
            ResourceKind.RECEIPT_REVERSAL to reversal(organisation, admin, marker, receipt),
        )
    }

    private fun receipt(
        organisation: UUID,
        admin: UUID,
        seeded: Map<ResourceKind, UUID>,
        cheque: Boolean = false,
    ): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(RECEIPT)
            .set(RECEIPT.ORGANISATION_ID, organisation)
            .set(RECEIPT.RECEIPT_NUMBER, if (cheque) "R00000003" else "R00000001")
            .set(RECEIPT.CHANNEL, if (cheque) "CHEQUE" else "BANK")
            .set(RECEIPT.BRANCH_ID, seeded.getValue(ResourceKind.BRANCH))
            .set(RECEIPT.SETTLEMENT_ACCOUNT_ID, seeded.getValue(ResourceKind.SETTLEMENT_ACCOUNT))
            .set(RECEIPT.MEMBER_ID, seeded.getValue(ResourceKind.CHANGED_MEMBER))
            .set(RECEIPT.AMOUNT, BigDecimal.TEN)
            .set(RECEIPT.CURRENCY_CODE, "KES")
            .set(RECEIPT.BUSINESS_DATE, now.toLocalDate())
            .set(RECEIPT.VALUE_DATE, now.toLocalDate())
            .set(RECEIPT.EXTERNAL_REFERENCE, if (cheque) "SEG-CHEQUE" else "SEG-SEEDED")
            .set(RECEIPT.SOURCE, "CAPTURED")
            .set(RECEIPT.STATUS, if (cheque) "UNCLEARED" else "ALLOCATED")
            .set(RECEIPT.SPLIT_BY, if (cheque) null else "PRIORITY")
            .set(RECEIPT.SETTLEMENT_JOURNAL_ID, seeded.getValue(ResourceKind.JOURNAL))
            .set(RECEIPT.CREATED_AT, now)
            .set(RECEIPT.CREATED_BY, admin)
            .set(RECEIPT.UPDATED_AT, now)
            .returning(RECEIPT.ID)
            .fetchSingle()
            .id!!
    }

    private fun cheque(
        organisation: UUID,
        admin: UUID,
        receipt: UUID,
        seeded: Map<ResourceKind, UUID>,
    ): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(CHEQUE)
            .set(CHEQUE.ORGANISATION_ID, organisation)
            .set(CHEQUE.DIRECTION, "IN")
            .set(CHEQUE.STATUS, "RECEIVED")
            .set(CHEQUE.RECEIPT_ID, receipt)
            .set(CHEQUE.SETTLEMENT_ACCOUNT_ID, seeded.getValue(ResourceKind.SETTLEMENT_ACCOUNT))
            .set(CHEQUE.CHEQUE_NUMBER, "1")
            .set(CHEQUE.BANK_CODE, "01")
            .set(CHEQUE.CHEQUE_DATE, now.toLocalDate())
            .set(CHEQUE.CREATED_AT, now)
            .set(CHEQUE.CREATED_BY, admin)
            .set(CHEQUE.UPDATED_AT, now)
            .returning(CHEQUE.ID)
            .fetchSingle()
            .id!!
    }

    private fun held(
        organisation: UUID,
        admin: UUID,
        receipt: UUID,
        seeded: Map<ResourceKind, UUID>,
    ) {
        val now = OffsetDateTime.now()
        dsl
            .insertInto(RECEIPT_ALLOCATION)
            .set(RECEIPT_ALLOCATION.ORGANISATION_ID, organisation)
            .set(RECEIPT_ALLOCATION.RECEIPT_ID, receipt)
            .set(RECEIPT_ALLOCATION.SEQUENCE, 1)
            .set(RECEIPT_ALLOCATION.OBLIGATION_TYPE, "HELD")
            .set(
                RECEIPT_ALLOCATION.OBLIGATION_REFERENCE,
                seeded.getValue(ResourceKind.CHANGED_MEMBER).toString(),
            ).set(RECEIPT_ALLOCATION.BRANCH_ID, seeded.getValue(ResourceKind.BRANCH))
            .set(RECEIPT_ALLOCATION.AMOUNT, BigDecimal.TEN)
            .set(RECEIPT_ALLOCATION.JOURNAL_ENTRY_ID, seeded.getValue(ResourceKind.JOURNAL))
            .set(RECEIPT_ALLOCATION.CREATED_AT, now)
            .set(RECEIPT_ALLOCATION.CREATED_BY, admin)
            .set(RECEIPT_ALLOCATION.UPDATED_AT, now)
            .execute()
    }

    private fun reversal(
        organisation: UUID,
        admin: UUID,
        marker: String,
        receipt: UUID,
    ): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(RECEIPT_REVERSAL)
            .set(RECEIPT_REVERSAL.ORGANISATION_ID, organisation)
            .set(RECEIPT_REVERSAL.RECEIPT_ID, receipt)
            .set(RECEIPT_REVERSAL.REQUEST_REASON, marker)
            .set(RECEIPT_REVERSAL.STATUS, "PENDING")
            .set(RECEIPT_REVERSAL.PROPOSED_BY, admin)
            .set(RECEIPT_REVERSAL.PROPOSED_AT, now)
            .set(RECEIPT_REVERSAL.CREATED_AT, now)
            .set(RECEIPT_REVERSAL.UPDATED_AT, now)
            .returning(RECEIPT_REVERSAL.ID)
            .fetchSingle()
            .id!!
    }
}
