package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.jooq.tables.references.RECEIPT_ALLOCATION
import com.finaxis.platform.jooq.tables.references.RECEIPT_REVERSAL
import com.finaxis.platform.jooq.tables.references.SUSPENSE_ITEM
import com.finaxis.platform.member.MemberDataEraser
import com.finaxis.platform.member.MemberHolding
import com.finaxis.platform.member.MemberHoldingEntry
import com.finaxis.platform.member.MemberHoldings
import com.finaxis.platform.payments.application.receipt.Receipt
import com.finaxis.platform.payments.application.receipt.ReceiptStore
import com.finaxis.platform.payments.domain.PaymentAmounts
import com.finaxis.platform.payments.domain.ReceiptPartType
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * A member's receipts for the access export, and the erasure of what was typed on them (#573).
 * Amounts, dates and the bank's own references are financial records and stay.
 */
@Component
class JooqReceiptPersonalData(
    private val dsl: DSLContext,
    private val receipts: ReceiptStore,
) : MemberHoldings,
    MemberDataEraser {
    override fun of(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberHolding> =
        dsl
            .selectFrom(RECEIPT)
            .where(RECEIPT.ORGANISATION_ID.eq(organisationId))
            .and(ReceiptNaming.everNamed(memberId))
            .orderBy(RECEIPT.BUSINESS_DATE, RECEIPT.ID)
            .fetch { it.toReceipt() }
            .map { holding(it, memberId) }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun erase(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ) {
        dsl
            .update(RECEIPT_REVERSAL)
            .set(RECEIPT_REVERSAL.REQUEST_REASON, ERASED)
            .set(
                RECEIPT_REVERSAL.DECISION_REASON,
                DSL
                    .`when`(RECEIPT_REVERSAL.DECISION_REASON.isNotNull, ERASED)
                    .otherwise(RECEIPT_REVERSAL.DECISION_REASON),
            ).set(RECEIPT_REVERSAL.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(RECEIPT_REVERSAL.UPDATED_BY, actorId)
            .set(RECEIPT_REVERSAL.ROW_VERSION, RECEIPT_REVERSAL.ROW_VERSION.plus(1))
            .where(RECEIPT_REVERSAL.ORGANISATION_ID.eq(organisationId))
            .and(askedOf(memberId))
            .execute()
        dsl
            .update(RECEIPT)
            .set(RECEIPT.PAYER_REFERENCE_ENC, null as String?)
            .set(RECEIPT.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(RECEIPT.UPDATED_BY, actorId)
            .set(RECEIPT.ROW_VERSION, RECEIPT.ROW_VERSION.plus(1))
            .where(RECEIPT.ORGANISATION_ID.eq(organisationId))
            .and(ReceiptNaming.lastNamed().eq(memberId))
            .and(RECEIPT.PAYER_REFERENCE_ENC.isNotNull)
            .execute()
    }

    /**
     * One receipt and what it paid while it named [memberId]. Its balance is what it left to be
     * held for them. What the payer typed is told to whom it names, or named last.
     */
    private fun holding(
        receipt: Receipt,
        memberId: UUID,
    ): MemberHolding {
        val paid = partsWhileNamed(receipt, memberId)
        val parts = receipts.partsOf(receipt).filter { it.id in paid }
        val held =
            parts
                .filter { it.type == ReceiptPartType.HELD && it.reversalJournalId == null }
                .sumOf { it.amount }
        return MemberHolding(
            kind = "RECEIPT",
            accountNumber = receipt.number,
            openedOn = receipt.businessDate,
            closedOn =
                if (receipt.memberId == memberId) {
                    receipt.reversedAt?.atOffset(ZoneOffset.UTC)?.toLocalDate()
                } else {
                    takenBackOn(receipt, memberId)
                },
            currencyCode = receipt.currencyCode,
            balance = PaymentAmounts.atMinorUnit(held, receipt.currencyCode),
            entries =
                parts.map {
                    MemberHoldingEntry(
                        date = receipt.valueDate,
                        type = it.type.name,
                        amount = PaymentAmounts.atMinorUnit(it.amount, receipt.currencyCode),
                        reason = null,
                    )
                },
            notes =
                listOfNotNull(payerReferenceFor(receipt, memberId)) + reasonsOf(receipt, memberId),
        )
    }

    private fun partsWhileNamed(
        receipt: Receipt,
        memberId: UUID,
    ): Set<UUID> =
        dsl
            .select(RECEIPT_ALLOCATION.ID)
            .from(RECEIPT_ALLOCATION)
            .join(RECEIPT)
            .on(RECEIPT.ORGANISATION_ID.eq(RECEIPT_ALLOCATION.ORGANISATION_ID))
            .and(RECEIPT.ID.eq(RECEIPT_ALLOCATION.RECEIPT_ID))
            .where(RECEIPT.ORGANISATION_ID.eq(receipt.organisationId))
            .and(RECEIPT.ID.eq(receipt.id))
            .and(ReceiptNaming.namedAt(RECEIPT_ALLOCATION.CREATED_AT).eq(memberId))
            .fetch { checkNotNull(it.value1()) }
            .toSet()

    private fun takenBackOn(
        receipt: Receipt,
        memberId: UUID,
    ): LocalDate? =
        dsl
            .select(DSL.max(SUSPENSE_ITEM.OPENED_ON))
            .from(SUSPENSE_ITEM)
            .where(SUSPENSE_ITEM.ORGANISATION_ID.eq(receipt.organisationId))
            .and(SUSPENSE_ITEM.RECEIPT_ID.eq(receipt.id))
            .and(SUSPENSE_ITEM.FORMER_MEMBER_ID.eq(memberId))
            .fetchSingle()
            .value1()

    private fun payerReferenceFor(
        receipt: Receipt,
        memberId: UUID,
    ): String? {
        val theirs =
            RECEIPT.ORGANISATION_ID
                .eq(receipt.organisationId)
                .and(RECEIPT.ID.eq(receipt.id))
                .and(ReceiptNaming.lastNamed().eq(memberId))
        return if (dsl.fetchExists(RECEIPT, theirs)) receipts.payerReferenceOf(receipt) else null
    }

    /** Requests to undo a receipt that named [memberId] when they were made. */
    private fun askedOf(memberId: UUID) =
        DSL.exists(
            DSL
                .selectOne()
                .from(RECEIPT)
                .where(RECEIPT.ORGANISATION_ID.eq(RECEIPT_REVERSAL.ORGANISATION_ID))
                .and(RECEIPT.ID.eq(RECEIPT_REVERSAL.RECEIPT_ID))
                .and(ReceiptNaming.namedAt(RECEIPT_REVERSAL.PROPOSED_AT).eq(memberId)),
        )

    private fun reasonsOf(
        receipt: Receipt,
        memberId: UUID,
    ): List<String> =
        dsl
            .select(RECEIPT_REVERSAL.REQUEST_REASON, RECEIPT_REVERSAL.DECISION_REASON)
            .from(RECEIPT_REVERSAL)
            .where(RECEIPT_REVERSAL.ORGANISATION_ID.eq(receipt.organisationId))
            .and(RECEIPT_REVERSAL.RECEIPT_ID.eq(receipt.id))
            .and(askedOf(memberId))
            .orderBy(RECEIPT_REVERSAL.PROPOSED_AT)
            .fetch { listOfNotNull(it.value1(), it.value2()) }
            .flatten()

    private companion object {
        const val ERASED = "[erased]"
    }
}
