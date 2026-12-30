package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.decryptText
import com.finaxis.platform.common.datakeys.encryptText
import com.finaxis.platform.common.persistence.ReferenceSequences
import com.finaxis.platform.jooq.tables.references.PAYOUT_INSTRUCTION
import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.jooq.tables.references.RECEIPT_ALLOCATION
import com.finaxis.platform.jooq.tables.references.STATEMENT_LINE
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.receipt.HeldMoney
import com.finaxis.platform.payments.application.receipt.NewReceipt
import com.finaxis.platform.payments.application.receipt.NewReceiptPart
import com.finaxis.platform.payments.application.receipt.Receipt
import com.finaxis.platform.payments.application.receipt.ReceiptFilter
import com.finaxis.platform.payments.application.receipt.ReceiptPart
import com.finaxis.platform.payments.application.receipt.ReceiptPlace
import com.finaxis.platform.payments.application.receipt.ReceiptStore
import com.finaxis.platform.payments.application.till.TillCash
import com.finaxis.platform.payments.domain.PayoutStatus
import com.finaxis.platform.payments.domain.ReceiptChannel
import com.finaxis.platform.payments.domain.ReceiptNumbers
import com.finaxis.platform.payments.domain.ReceiptPartType
import com.finaxis.platform.payments.domain.ReceiptSplit
import com.finaxis.platform.payments.domain.ReceiptStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Record2
import org.jooq.Result
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** `receipt` and `receipt_allocation` (`V117`); tenant-scoped throughout. */
@Component
@Suppress("TooManyFunctions") // One method per query of the port.
class JooqReceiptStore(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : ReceiptStore {
    override fun nextNumber(organisationId: UUID): String =
        ReceiptNumbers.of(
            ReferenceSequences.next(
                dsl,
                organisationId,
                SEQUENCE,
                OffsetDateTime.now(ZoneOffset.UTC),
            ),
        )

    override fun insert(
        organisationId: UUID,
        receipt: NewReceipt,
        actorId: UUID,
    ): Receipt {
        val now = DSL.currentOffsetDateTime()
        return dsl
            .insertInto(RECEIPT)
            .set(RECEIPT.ID, receipt.id)
            .set(RECEIPT.ORGANISATION_ID, organisationId)
            .set(RECEIPT.RECEIPT_NUMBER, receipt.number)
            .set(RECEIPT.CHANNEL, receipt.channel.name)
            .set(RECEIPT.BRANCH_ID, receipt.branchId)
            .set(RECEIPT.SETTLEMENT_ACCOUNT_ID, receipt.settlementAccountId)
            .set(RECEIPT.TILL_SESSION_ID, receipt.tillSessionId)
            .set(RECEIPT.MEMBER_ID, receipt.memberId)
            .set(RECEIPT.EMPLOYER_ID, receipt.employerId)
            .set(RECEIPT.PARENT_RECEIPT_ID, receipt.parentReceiptId)
            .set(RECEIPT.AMOUNT, receipt.amount)
            .set(RECEIPT.CURRENCY_CODE, receipt.currencyCode)
            .set(RECEIPT.BUSINESS_DATE, receipt.businessDate)
            .set(RECEIPT.VALUE_DATE, receipt.valueDate)
            .set(RECEIPT.EXTERNAL_REFERENCE, receipt.reference)
            .set(
                RECEIPT.PAYER_REFERENCE_ENC,
                receipt.payerReference?.let {
                    cipher.encryptText(
                        organisationId,
                        ReceiptCiphertextSource.payerContext(receipt.id),
                        it,
                    )
                },
            ).set(RECEIPT.SOURCE, receipt.source.name)
            .set(RECEIPT.STATUS, receipt.status.name)
            .set(RECEIPT.SPLIT_BY, receipt.split?.name)
            .set(RECEIPT.SETTLEMENT_JOURNAL_ID, receipt.settlementJournalId)
            .set(RECEIPT.CREATED_AT, now)
            .set(RECEIPT.CREATED_BY, actorId)
            .set(RECEIPT.UPDATED_AT, now)
            .set(RECEIPT.UPDATED_BY, actorId)
            .returning()
            .fetchSingle()
            .toReceipt()
    }

    override fun insertPart(
        receipt: Receipt,
        part: NewReceiptPart,
        actorId: UUID,
    ) {
        val now = DSL.currentOffsetDateTime()
        dsl
            .insertInto(RECEIPT_ALLOCATION)
            .set(RECEIPT_ALLOCATION.ORGANISATION_ID, receipt.organisationId)
            .set(RECEIPT_ALLOCATION.RECEIPT_ID, receipt.id)
            .set(RECEIPT_ALLOCATION.SEQUENCE, part.sequence)
            .set(RECEIPT_ALLOCATION.OBLIGATION_TYPE, part.type.name)
            .set(RECEIPT_ALLOCATION.OBLIGATION_REFERENCE, part.reference)
            .set(RECEIPT_ALLOCATION.BRANCH_ID, part.branchId)
            .set(RECEIPT_ALLOCATION.AMOUNT, part.amount)
            .set(RECEIPT_ALLOCATION.JOURNAL_ENTRY_ID, part.journalId)
            .set(RECEIPT_ALLOCATION.CLEARING_JOURNAL_ID, part.clearingJournalId)
            .set(RECEIPT_ALLOCATION.CREATED_AT, now)
            .set(RECEIPT_ALLOCATION.CREATED_BY, actorId)
            .set(RECEIPT_ALLOCATION.UPDATED_AT, now)
            .set(RECEIPT_ALLOCATION.UPDATED_BY, actorId)
            .execute()
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): Receipt? {
        val query =
            dsl
                .selectFrom(RECEIPT)
                .where(RECEIPT.ORGANISATION_ID.eq(organisationId))
                .and(RECEIPT.ID.eq(id))
        val row = if (forUpdate) query.forUpdate().fetchOne() else query.fetchOne()
        return row?.toReceipt()
    }

    override fun findByReference(
        organisationId: UUID,
        place: ReceiptPlace,
        reference: String,
    ): Receipt? =
        dsl
            .selectFrom(RECEIPT)
            .where(RECEIPT.ORGANISATION_ID.eq(organisationId))
            .and(RECEIPT.EXTERNAL_REFERENCE.eq(reference))
            .and(RECEIPT.STATUS.ne(ReceiptStatus.BOUNCED.name))
            .and(
                place.settlementAccountId?.let { RECEIPT.SETTLEMENT_ACCOUNT_ID.eq(it) }
                    ?: place.tillSessionId?.let { RECEIPT.TILL_SESSION_ID.eq(it) }
                    ?: RECEIPT.CHANNEL.eq(ReceiptChannel.INTERNAL.name),
            ).fetchOne()
            ?.toReceipt()

    override fun partsOf(receipt: Receipt): List<ReceiptPart> =
        dsl
            .selectFrom(RECEIPT_ALLOCATION)
            .where(RECEIPT_ALLOCATION.ORGANISATION_ID.eq(receipt.organisationId))
            .and(RECEIPT_ALLOCATION.RECEIPT_ID.eq(receipt.id))
            .orderBy(RECEIPT_ALLOCATION.SEQUENCE)
            .fetch { it.toPart() }

    override fun payerReferenceOf(receipt: Receipt): String? =
        dsl
            .select(RECEIPT.PAYER_REFERENCE_ENC)
            .from(RECEIPT)
            .where(RECEIPT.ORGANISATION_ID.eq(receipt.organisationId))
            .and(RECEIPT.ID.eq(receipt.id))
            .fetchOne()
            ?.value1()
            ?.let {
                cipher.decryptText(
                    receipt.organisationId,
                    ReceiptCiphertextSource.payerContext(receipt.id),
                    it,
                )
            }

    override fun list(
        organisationId: UUID,
        filter: ReceiptFilter,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): PaymentPage<Receipt> {
        val condition =
            listOfNotNull(
                RECEIPT.ORGANISATION_ID.eq(organisationId),
                visibleBranchIds?.let { RECEIPT.BRANCH_ID.`in`(it) },
            ).plus(conditionsOf(filter)).reduce(Condition::and)
        return PaymentPage(
            items =
                dsl
                    .selectFrom(RECEIPT)
                    .where(condition)
                    .orderBy(RECEIPT.BUSINESS_DATE.desc(), RECEIPT.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toReceipt() },
            totalItems = dsl.fetchCount(RECEIPT, condition).toLong(),
        )
    }

    override fun heldFor(
        organisationId: UUID,
        memberId: UUID,
    ): List<HeldMoney> {
        val member =
            RECEIPT.ORGANISATION_ID.eq(organisationId).and(RECEIPT.MEMBER_ID.eq(memberId))
        val left =
            dsl
                .select(RECEIPT_ALLOCATION.BRANCH_ID, DSL.sum(RECEIPT_ALLOCATION.AMOUNT))
                .from(RECEIPT_ALLOCATION)
                .join(RECEIPT)
                .on(RECEIPT.ORGANISATION_ID.eq(RECEIPT_ALLOCATION.ORGANISATION_ID))
                .and(RECEIPT.ID.eq(RECEIPT_ALLOCATION.RECEIPT_ID))
                .where(member)
                .and(RECEIPT_ALLOCATION.OBLIGATION_TYPE.eq(ReceiptPartType.HELD.name))
                .and(RECEIPT_ALLOCATION.REVERSAL_JOURNAL_ID.isNull)
                .groupBy(RECEIPT_ALLOCATION.BRANCH_ID)
                .fetch()
        val applied =
            dsl
                .select(RECEIPT.BRANCH_ID, DSL.sum(RECEIPT.AMOUNT))
                .from(RECEIPT)
                .where(member)
                .and(RECEIPT.CHANNEL.eq(ReceiptChannel.INTERNAL.name))
                .and(RECEIPT.STATUS.ne(ReceiptStatus.REVERSED.name))
                .groupBy(RECEIPT.BRANCH_ID)
                .fetch()
        val paidBack =
            dsl
                .select(PAYOUT_INSTRUCTION.BRANCH_ID, DSL.sum(PAYOUT_INSTRUCTION.AMOUNT))
                .from(PAYOUT_INSTRUCTION)
                .where(PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(organisationId))
                .and(PAYOUT_INSTRUCTION.MEMBER_ID.eq(memberId))
                .and(PAYOUT_INSTRUCTION.SOURCE_MODULE.eq(TillCash.SOURCE_MODULE))
                .and(PAYOUT_INSTRUCTION.STATUS.notIn(RETURNED))
                .groupBy(PAYOUT_INSTRUCTION.BRANCH_ID)
                .fetch()
        return heldBy(left.byBranch(), listOf(applied.byBranch(), paidBack.byBranch()))
    }

    override fun isMatched(receipt: Receipt): Boolean =
        // A member's part of an employer's payment came with it.
        receipt.channel == ReceiptChannel.CHECK_OFF ||
            (receipt.channel == ReceiptChannel.CHEQUE && receipt.status in CLEARED) ||
            dsl.fetchExists(
                STATEMENT_LINE,
                STATEMENT_LINE.ORGANISATION_ID
                    .eq(receipt.organisationId)
                    .and(STATEMENT_LINE.RECEIPT_ID.eq(receipt.id)),
            )

    override fun markPartReversed(
        organisationId: UUID,
        part: ReceiptPart,
        journalId: UUID,
        actorId: UUID,
    ) {
        val rows =
            dsl
                .update(RECEIPT_ALLOCATION)
                .set(RECEIPT_ALLOCATION.REVERSAL_JOURNAL_ID, journalId)
                .set(RECEIPT_ALLOCATION.REVERSED_AT, DSL.currentOffsetDateTime())
                .set(RECEIPT_ALLOCATION.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(RECEIPT_ALLOCATION.UPDATED_BY, actorId)
                .set(RECEIPT_ALLOCATION.ROW_VERSION, RECEIPT_ALLOCATION.ROW_VERSION.plus(1))
                .where(RECEIPT_ALLOCATION.ORGANISATION_ID.eq(organisationId))
                .and(RECEIPT_ALLOCATION.ID.eq(part.id))
                .and(RECEIPT_ALLOCATION.REVERSAL_JOURNAL_ID.isNull)
                .execute()
        check(rows == 1) { "The part of a receipt was undone before." }
    }

    override fun markReversed(
        receipt: Receipt,
        actorId: UUID,
    ): Receipt =
        change(
            receipt,
            actorId,
            mapOf(
                RECEIPT.STATUS to ReceiptStatus.REVERSED.name,
                RECEIPT.REVERSED_AT to DSL.currentOffsetDateTime(),
            ),
        )

    override fun identify(
        receipt: Receipt,
        memberId: UUID,
        split: ReceiptSplit,
        actorId: UUID,
    ): Receipt =
        change(
            receipt,
            actorId,
            mapOf(
                RECEIPT.STATUS to ReceiptStatus.ALLOCATED.name,
                RECEIPT.MEMBER_ID to memberId,
                RECEIPT.SPLIT_BY to split.name,
            ),
        )

    override fun identifyEmployer(
        receipt: Receipt,
        employerId: UUID,
        actorId: UUID,
    ): Receipt =
        change(
            receipt,
            actorId,
            mapOf(
                RECEIPT.STATUS to ReceiptStatus.SPLIT.name,
                RECEIPT.EMPLOYER_ID to employerId,
            ),
        )

    override fun toSuspense(
        receipt: Receipt,
        actorId: UUID,
    ): Receipt =
        change(
            receipt,
            actorId,
            mapOf(
                RECEIPT.STATUS to ReceiptStatus.IN_SUSPENSE.name,
                RECEIPT.MEMBER_ID to null,
                RECEIPT.EMPLOYER_ID to null,
                RECEIPT.SPLIT_BY to null,
            ),
        )

    override fun moveToBank(
        receipt: Receipt,
        settlementAccountId: UUID,
        on: LocalDate,
        actorId: UUID,
    ): Receipt =
        change(
            receipt,
            actorId,
            mapOf(
                RECEIPT.SETTLEMENT_ACCOUNT_ID to settlementAccountId,
                RECEIPT.VALUE_DATE to on,
            ),
        )

    override fun markBounced(
        receipt: Receipt,
        actorId: UUID,
    ): Receipt = change(receipt, actorId, mapOf(RECEIPT.STATUS to ReceiptStatus.BOUNCED.name))

    private fun change(
        receipt: Receipt,
        actorId: UUID,
        values: Map<Field<*>, Any?>,
    ): Receipt {
        val rows =
            dsl
                .update(RECEIPT)
                .set(values)
                .set(RECEIPT.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(RECEIPT.UPDATED_BY, actorId)
                .set(RECEIPT.ROW_VERSION, RECEIPT.ROW_VERSION.plus(1))
                .where(RECEIPT.ORGANISATION_ID.eq(receipt.organisationId))
                .and(RECEIPT.ID.eq(receipt.id))
                .and(RECEIPT.ROW_VERSION.eq(receipt.rowVersion))
                .execute()
        check(rows == 1) { "The locked receipt was not written." }
        return checkNotNull(find(receipt.organisationId, receipt.id))
    }

    private fun conditionsOf(filter: ReceiptFilter): List<Condition> =
        listOfNotNull(
            filter.status?.let { RECEIPT.STATUS.eq(it.name) },
            filter.channel?.let { RECEIPT.CHANNEL.eq(it.name) },
            filter.memberId?.let { RECEIPT.MEMBER_ID.eq(it) },
            filter.employerId?.let { RECEIPT.EMPLOYER_ID.eq(it) },
            filter.settlementAccountId?.let { RECEIPT.SETTLEMENT_ACCOUNT_ID.eq(it) },
            filter.branchId?.let { RECEIPT.BRANCH_ID.eq(it) },
            filter.from?.let { RECEIPT.BUSINESS_DATE.ge(it) },
            filter.to?.let { RECEIPT.BUSINESS_DATE.le(it) },
            filter.number?.let { RECEIPT.RECEIPT_NUMBER.eq(it) },
        )

    private fun Result<Record2<UUID?, BigDecimal?>>.byBranch(): Map<UUID, BigDecimal> =
        associate { checkNotNull(it.value1()) to checkNotNull(it.value2()) }

    private fun heldBy(
        left: Map<UUID, BigDecimal>,
        used: List<Map<UUID, BigDecimal>>,
    ): List<HeldMoney> =
        left
            .map { (branch, amount) ->
                HeldMoney(branch, used.fold(amount) { rest, by -> rest - (by[branch] ?: ZERO) })
            }.filter { it.amount.signum() != 0 }
            .sortedBy { it.branchId }

    private companion object {
        /** The tenant's own count of receipts. */
        const val SEQUENCE = "RECEIPT"
        val ZERO: BigDecimal = BigDecimal.ZERO

        /** What the receipt of a cheque is once the money is in the bank. */
        val CLEARED = setOf(ReceiptStatus.ALLOCATED, ReceiptStatus.IN_SUSPENSE)

        /** A payout that ended so is held for the member again. */
        val RETURNED = listOf(PayoutStatus.FAILED.name, PayoutStatus.CANCELLED.name)
    }
}
