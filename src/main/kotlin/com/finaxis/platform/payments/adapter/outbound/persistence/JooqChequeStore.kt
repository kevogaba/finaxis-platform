package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.decryptText
import com.finaxis.platform.common.datakeys.encryptText
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.CHEQUE
import com.finaxis.platform.jooq.tables.references.PAYOUT_INSTRUCTION
import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.jooq.tables.references.RECEIPT_ALLOCATION
import com.finaxis.platform.jooq.tables.references.STATEMENT_LINE
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.cheque.Cheque
import com.finaxis.platform.payments.application.cheque.ChequeBounce
import com.finaxis.platform.payments.application.cheque.ChequeBounceFees
import com.finaxis.platform.payments.application.cheque.ChequeFeePayment
import com.finaxis.platform.payments.application.cheque.ChequeFilter
import com.finaxis.platform.payments.application.cheque.ChequeSettlement
import com.finaxis.platform.payments.application.cheque.ChequeStore
import com.finaxis.platform.payments.application.cheque.ChequeSubject
import com.finaxis.platform.payments.application.cheque.ReceivedChequeFacts
import com.finaxis.platform.payments.application.payout.Payout
import com.finaxis.platform.payments.application.receipt.Receipt
import com.finaxis.platform.payments.domain.ChequeBounceReason
import com.finaxis.platform.payments.domain.ChequeDirection
import com.finaxis.platform.payments.domain.ChequeNumbers
import com.finaxis.platform.payments.domain.ChequeStatus
import com.finaxis.platform.payments.domain.ReceiptPartType
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Record
import org.jooq.SelectOnConditionStep
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** `cheque` (`V122`) with the receipt or payout it is about; tenant-scoped throughout. */
@Component
@Suppress("TooManyFunctions") // One method per query of the port.
class JooqChequeStore(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : ChequeStore {
    override fun insertReceived(
        receipt: Receipt,
        facts: ReceivedChequeFacts,
        actorId: UUID,
    ): Cheque {
        val id = uuidV7() // The envelope of the drawer is bound to it.
        insert(
            receipt.organisationId,
            actorId,
            mapOf(
                CHEQUE.ID to id,
                CHEQUE.DIRECTION to ChequeDirection.IN.name,
                CHEQUE.STATUS to ChequeStatus.RECEIVED.name,
                CHEQUE.RECEIPT_ID to receipt.id,
                CHEQUE.SETTLEMENT_ACCOUNT_ID to facts.settlementAccountId,
                CHEQUE.CHEQUE_NUMBER to facts.number,
                CHEQUE.BANK_CODE to facts.bankCode,
                CHEQUE.CHEQUE_DATE to facts.chequeDate,
                CHEQUE.DRAWER_ENC to facts.drawer?.let { sealed(receipt.organisationId, id, it) },
            ),
        )
        return checkNotNull(find(receipt.organisationId, id))
    }

    private fun sealed(
        organisationId: UUID,
        chequeId: UUID,
        drawer: String,
    ): String =
        cipher.encryptText(organisationId, ChequeCiphertextSource.drawerContext(chequeId), drawer)

    override fun insertIssued(
        payout: Payout,
        settlementAccountId: UUID,
        number: String,
        chequeDate: LocalDate,
        actorId: UUID,
    ): Cheque {
        val id =
            insert(
                payout.organisationId,
                actorId,
                mapOf(
                    CHEQUE.DIRECTION to ChequeDirection.OUT.name,
                    CHEQUE.STATUS to ChequeStatus.ISSUED.name,
                    CHEQUE.PAYOUT_INSTRUCTION_ID to payout.id,
                    CHEQUE.SETTLEMENT_ACCOUNT_ID to settlementAccountId,
                    CHEQUE.CHEQUE_NUMBER to number,
                    CHEQUE.CHEQUE_DATE to chequeDate,
                ),
            )
        return checkNotNull(find(payout.organisationId, id))
    }

    private fun insert(
        organisationId: UUID,
        actorId: UUID,
        values: Map<out Field<*>, Any?>,
    ): UUID {
        val now = DSL.currentOffsetDateTime()
        return checkNotNull(
            dsl
                .insertInto(CHEQUE)
                .set(CHEQUE.ORGANISATION_ID, organisationId)
                .set(CHEQUE.CREATED_AT, now)
                .set(CHEQUE.CREATED_BY, actorId)
                .set(CHEQUE.UPDATED_AT, now)
                .set(CHEQUE.UPDATED_BY, actorId)
                .set(values)
                .returning(CHEQUE.ID)
                .fetchSingle()
                .id,
        )
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): Cheque? {
        val query = select().where(CHEQUE.ORGANISATION_ID.eq(organisationId)).and(CHEQUE.ID.eq(id))
        val row = if (forUpdate) query.forUpdate().of(CHEQUE).fetchOne() else query.fetchOne()
        return row?.toCheque()
    }

    override fun findReceived(
        organisationId: UUID,
        reference: String,
    ): Cheque? =
        select()
            .where(CHEQUE.ORGANISATION_ID.eq(organisationId))
            .and(CHEQUE.DIRECTION.eq(ChequeDirection.IN.name))
            .and(CHEQUE.STATUS.ne(ChequeStatus.BOUNCED.name))
            .and(RECEIPT.EXTERNAL_REFERENCE.eq(reference))
            .fetchOne()
            ?.toCheque()

    override fun findIssued(
        organisationId: UUID,
        payoutId: UUID,
    ): Cheque? =
        select()
            .where(CHEQUE.ORGANISATION_ID.eq(organisationId))
            .and(CHEQUE.PAYOUT_INSTRUCTION_ID.eq(payoutId))
            .and(CHEQUE.STATUS.ne(ChequeStatus.CANCELLED.name))
            .fetchOne()
            ?.toCheque()

    override fun awaited(
        organisationId: UUID,
        settlementAccountId: UUID,
        reference: String,
        amount: BigDecimal,
    ): List<Cheque> {
        val number = ChequeNumbers.significant(reference) ?: return emptyList()
        return select()
            .where(CHEQUE.ORGANISATION_ID.eq(organisationId))
            .and(CHEQUE.SETTLEMENT_ACCOUNT_ID.eq(settlementAccountId))
            .and(CHEQUE.DIRECTION.eq(ChequeDirection.IN.name))
            .and(CHEQUE.STATUS.ne(ChequeStatus.BOUNCED.name))
            .and(DSL.ltrim(CHEQUE.CHEQUE_NUMBER, "0").eq(number))
            .and(RECEIPT.AMOUNT.eq(amount))
            .andNotExists(
                DSL
                    .selectOne()
                    .from(STATEMENT_LINE)
                    .where(STATEMENT_LINE.ORGANISATION_ID.eq(CHEQUE.ORGANISATION_ID))
                    .and(STATEMENT_LINE.RECEIPT_ID.eq(CHEQUE.RECEIPT_ID)),
            ).limit(2)
            .fetch { it.toCheque() }
    }

    override fun drawerOf(cheque: Cheque): String? =
        dsl
            .select(CHEQUE.DRAWER_ENC)
            .from(CHEQUE)
            .where(CHEQUE.ORGANISATION_ID.eq(cheque.organisationId))
            .and(CHEQUE.ID.eq(cheque.id))
            .fetchOne()
            ?.value1()
            ?.let {
                cipher.decryptText(
                    cheque.organisationId,
                    ChequeCiphertextSource.drawerContext(cheque.id),
                    it,
                )
            }

    override fun list(
        organisationId: UUID,
        filter: ChequeFilter,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): PaymentPage<Cheque> {
        val condition =
            listOfNotNull(
                CHEQUE.ORGANISATION_ID.eq(organisationId),
                visibleBranchIds?.let { BRANCH.`in`(it) },
                CHEQUE.DIRECTION.eq(filter.direction.name),
                filter.status?.let { CHEQUE.STATUS.eq(it.name) },
                filter.settlementAccountId?.let { CHEQUE.SETTLEMENT_ACCOUNT_ID.eq(it) },
                filter.memberId?.let { MEMBER.eq(it) },
                filter.branchId?.let { BRANCH.eq(it) },
            ).reduce(Condition::and)
        return PaymentPage(
            items =
                select()
                    .where(condition)
                    .orderBy(CHEQUE.CREATED_AT.desc(), CHEQUE.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toCheque() },
            totalItems = dsl.fetchCount(select().where(condition)).toLong(),
        )
    }

    override fun clear(
        cheque: Cheque,
        settlement: ChequeSettlement,
        actorId: UUID,
    ): Cheque = settle(cheque, ChequeStatus.CLEARED, settlement, actorId)

    override fun bounce(
        cheque: Cheque,
        settlement: ChequeSettlement,
        bounce: ChequeBounce,
        actorId: UUID,
    ): Cheque =
        settle(
            cheque,
            ChequeStatus.BOUNCED,
            settlement,
            actorId,
            mapOf(
                CHEQUE.BOUNCE_REASON to bounce.reason.name,
                CHEQUE.BOUNCE_FEE to bounce.fee,
            ),
        )

    override fun present(
        cheque: Cheque,
        on: LocalDate,
        actorId: UUID,
    ): Cheque =
        change(
            cheque,
            actorId,
            mapOf(
                CHEQUE.STATUS to ChequeStatus.PRESENTED.name,
                CHEQUE.SETTLED_ON to on,
            ),
        )

    override fun cancel(
        cheque: Cheque,
        settlement: ChequeSettlement,
        actorId: UUID,
    ): Cheque = settle(cheque, ChequeStatus.CANCELLED, settlement, actorId)

    private fun settle(
        cheque: Cheque,
        status: ChequeStatus,
        settlement: ChequeSettlement,
        actorId: UUID,
        more: Map<Field<*>, Any?> = emptyMap(),
    ): Cheque =
        change(
            cheque,
            actorId,
            mapOf<Field<*>, Any?>(
                CHEQUE.STATUS to status.name,
                CHEQUE.SETTLED_ON to settlement.on,
                CHEQUE.SETTLED_JOURNAL_ID to settlement.journalId,
            ) + more,
        )

    override fun unpaidFees(
        organisationId: UUID,
        memberId: UUID,
    ): List<Cheque> =
        select()
            .where(CHEQUE.ORGANISATION_ID.eq(organisationId))
            .and(RECEIPT.MEMBER_ID.eq(memberId))
            .and(CHEQUE.STATUS.eq(ChequeStatus.BOUNCED.name))
            .and(CHEQUE.BOUNCE_FEE.gt(CHEQUE.BOUNCE_FEE_PAID))
            .orderBy(CHEQUE.SETTLED_ON, CHEQUE.ID)
            .fetch { it.toCheque() }

    override fun changeFeePaid(
        cheque: Cheque,
        change: BigDecimal,
        actorId: UUID,
    ) {
        val paid = CHEQUE.BOUNCE_FEE_PAID.plus(change)
        change(cheque, actorId, mapOf(CHEQUE.BOUNCE_FEE_PAID to paid))
    }

    override fun feePaidBy(
        organisationId: UUID,
        journalId: UUID,
    ): ChequeFeePayment? =
        dsl
            .select(RECEIPT_ALLOCATION.OBLIGATION_REFERENCE, RECEIPT_ALLOCATION.AMOUNT)
            .from(RECEIPT_ALLOCATION)
            .where(RECEIPT_ALLOCATION.ORGANISATION_ID.eq(organisationId))
            .and(RECEIPT_ALLOCATION.JOURNAL_ENTRY_ID.eq(journalId))
            .and(RECEIPT_ALLOCATION.OBLIGATION_TYPE.eq(ReceiptPartType.FEE.name))
            .and(RECEIPT_ALLOCATION.OBLIGATION_REFERENCE.startsWith(ChequeBounceFees.PREFIX))
            .fetchOne { row ->
                ChequeFeePayment(
                    chequeId =
                        UUID.fromString(
                            checkNotNull(row.value1()).removePrefix(ChequeBounceFees.PREFIX),
                        ),
                    amount = checkNotNull(row.value2()),
                )
            }

    override fun isUnclearedFor(
        organisationId: UUID,
        memberId: UUID,
    ): Boolean =
        dsl.fetchExists(
            select()
                .where(CHEQUE.ORGANISATION_ID.eq(organisationId))
                .and(RECEIPT.MEMBER_ID.eq(memberId))
                .and(CHEQUE.STATUS.eq(ChequeStatus.RECEIVED.name)),
        )

    /** Every cheque has exactly one of the two. */
    private fun select(): SelectOnConditionStep<out Record> =
        dsl
            .select(CHEQUE.asterisk())
            .select(NUMBER, MEMBER, BRANCH, AMOUNT, CURRENCY)
            .from(CHEQUE)
            .leftJoin(RECEIPT)
            .on(RECEIPT.ORGANISATION_ID.eq(CHEQUE.ORGANISATION_ID))
            .and(RECEIPT.ID.eq(CHEQUE.RECEIPT_ID))
            .leftJoin(PAYOUT_INSTRUCTION)
            .on(PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(CHEQUE.ORGANISATION_ID))
            .and(PAYOUT_INSTRUCTION.ID.eq(CHEQUE.PAYOUT_INSTRUCTION_ID))

    private fun change(
        cheque: Cheque,
        actorId: UUID,
        values: Map<out Field<*>, Any?>,
    ): Cheque {
        val rows =
            dsl
                .update(CHEQUE)
                .set(CHEQUE.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(CHEQUE.UPDATED_BY, actorId)
                .set(CHEQUE.ROW_VERSION, CHEQUE.ROW_VERSION.plus(1))
                .set(values)
                .where(CHEQUE.ORGANISATION_ID.eq(cheque.organisationId))
                .and(CHEQUE.ID.eq(cheque.id))
                .and(CHEQUE.ROW_VERSION.eq(cheque.rowVersion))
                .execute()
        check(rows == 1) { "The cheque was locked and still changed." }
        return checkNotNull(find(cheque.organisationId, cheque.id))
    }

    private fun Record.toCheque(): Cheque =
        Cheque(
            id = checkNotNull(get(CHEQUE.ID)),
            organisationId = checkNotNull(get(CHEQUE.ORGANISATION_ID)),
            direction = ChequeDirection.valueOf(checkNotNull(get(CHEQUE.DIRECTION))),
            status = ChequeStatus.valueOf(checkNotNull(get(CHEQUE.STATUS))),
            receiptId = get(CHEQUE.RECEIPT_ID),
            payoutId = get(CHEQUE.PAYOUT_INSTRUCTION_ID),
            settlementAccountId = checkNotNull(get(CHEQUE.SETTLEMENT_ACCOUNT_ID)),
            number = checkNotNull(get(CHEQUE.CHEQUE_NUMBER)),
            bankCode = get(CHEQUE.BANK_CODE),
            chequeDate = checkNotNull(get(CHEQUE.CHEQUE_DATE)),
            settledOn = get(CHEQUE.SETTLED_ON),
            settledJournalId = get(CHEQUE.SETTLED_JOURNAL_ID),
            bounce =
                get(CHEQUE.BOUNCE_REASON)?.let {
                    ChequeBounce(
                        ChequeBounceReason.valueOf(it),
                        get(CHEQUE.BOUNCE_FEE),
                        checkNotNull(get(CHEQUE.BOUNCE_FEE_PAID)),
                    )
                },
            subject =
                ChequeSubject(
                    number = checkNotNull(get(NUMBER)),
                    memberId = get(MEMBER),
                    branchId = checkNotNull(get(BRANCH)),
                    amount = checkNotNull(get(AMOUNT)),
                    currencyCode = checkNotNull(get(CURRENCY)),
                ),
            recordedBy = get(CHEQUE.CREATED_BY),
            recordedAt = checkNotNull(get(CHEQUE.CREATED_AT)).toInstant(),
            rowVersion = checkNotNull(get(CHEQUE.ROW_VERSION)),
        )

    private companion object {
        val NUMBER: Field<String?> =
            DSL
                .coalesce(RECEIPT.RECEIPT_NUMBER, PAYOUT_INSTRUCTION.PAYOUT_NUMBER)
                .`as`("subject_number")
        val AMOUNT: Field<BigDecimal?> =
            DSL.coalesce(RECEIPT.AMOUNT, PAYOUT_INSTRUCTION.AMOUNT).`as`("subject_amount")
        val CURRENCY: Field<String?> =
            DSL
                .coalesce(RECEIPT.CURRENCY_CODE, PAYOUT_INSTRUCTION.CURRENCY_CODE)
                .`as`("subject_currency")

        // Conditions name these two, so they carry no alias.
        val MEMBER: Field<UUID?> =
            DSL.coalesce(RECEIPT.MEMBER_ID, PAYOUT_INSTRUCTION.MEMBER_ID)
        val BRANCH: Field<UUID?> =
            DSL.coalesce(RECEIPT.BRANCH_ID, PAYOUT_INSTRUCTION.BRANCH_ID)
    }
}
