package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.jooq.tables.references.MEMBER_PAYOUT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.PAYOUT_BATCH
import com.finaxis.platform.jooq.tables.references.PAYOUT_INSTRUCTION
import com.finaxis.platform.jooq.tables.references.SETTLEMENT_ACCOUNT
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.payout.Payout
import com.finaxis.platform.payments.application.payout.PayoutBatch
import com.finaxis.platform.payments.application.payout.PayoutBatchStore
import com.finaxis.platform.payments.application.settlement.SettlementAccount
import com.finaxis.platform.payments.domain.MemberPayoutAccountStatus
import com.finaxis.platform.payments.domain.PayoutBatchStatus
import com.finaxis.platform.payments.domain.PayoutFileLine
import com.finaxis.platform.payments.domain.PayoutStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** `payout_batch` (`V116`) and the payouts bound to it; tenant-scoped throughout. */
@Component
class JooqPayoutBatchStore(
    private val dsl: DSLContext,
    private val cipher: PayoutBeneficiaryCipher,
) : PayoutBatchStore {
    override fun lockPayable(
        organisationId: UUID,
        channel: PayoutChannel,
        payoutIds: Set<UUID>?,
        limit: Int,
    ): List<Payout> =
        dsl
            .selectFrom(PAYOUT_INSTRUCTION)
            .where(PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(organisationId))
            .and(PAYOUT_INSTRUCTION.STATUS.eq(PayoutStatus.PENDING.name))
            .and(PAYOUT_INSTRUCTION.CHANNEL.eq(channel.name))
            .and(PAYOUT_INSTRUCTION.PAYOUT_BATCH_ID.isNull)
            .and(payoutIds?.let { PAYOUT_INSTRUCTION.ID.`in`(it) } ?: DSL.noCondition())
            .andExists(
                dsl
                    .selectOne()
                    .from(MEMBER_PAYOUT_ACCOUNT)
                    .where(isAccountInUse()),
            ).orderBy(PAYOUT_INSTRUCTION.PROPOSED_AT, PAYOUT_INSTRUCTION.ID)
            .limit(limit)
            .forUpdate()
            .of(PAYOUT_INSTRUCTION)
            .fetch { it.toPayout() }

    override fun insert(
        account: SettlementAccount,
        fileProfileId: UUID,
        payouts: List<Payout>,
        actorId: UUID,
    ): PayoutBatch {
        val now = DSL.currentOffsetDateTime()
        val id =
            checkNotNull(
                dsl
                    .insertInto(PAYOUT_BATCH)
                    .set(PAYOUT_BATCH.ORGANISATION_ID, account.organisationId)
                    .set(PAYOUT_BATCH.SETTLEMENT_ACCOUNT_ID, account.id)
                    .set(PAYOUT_BATCH.FILE_PROFILE_ID, fileProfileId)
                    .set(PAYOUT_BATCH.PAYOUT_COUNT, payouts.size)
                    .set(PAYOUT_BATCH.TOTAL_AMOUNT, payouts.sumOf { it.amount })
                    .set(PAYOUT_BATCH.STATUS, PayoutBatchStatus.PENDING.name)
                    .set(PAYOUT_BATCH.PROPOSED_BY, actorId)
                    .set(PAYOUT_BATCH.PROPOSED_AT, now)
                    .set(PAYOUT_BATCH.CREATED_AT, now)
                    .set(PAYOUT_BATCH.CREATED_BY, actorId)
                    .set(PAYOUT_BATCH.UPDATED_AT, now)
                    .set(PAYOUT_BATCH.UPDATED_BY, actorId)
                    .returning(PAYOUT_BATCH.ID)
                    .fetchSingle()
                    .id,
            )
        val rows =
            updatePayouts(
                PAYOUT_INSTRUCTION.ORGANISATION_ID
                    .eq(account.organisationId)
                    .and(PAYOUT_INSTRUCTION.ID.`in`(payouts.map { it.id })),
                actorId,
                mapOf(PAYOUT_INSTRUCTION.PAYOUT_BATCH_ID to id),
            )
        check(rows == payouts.size) { "Not every locked payout joined the batch." }
        return checkNotNull(find(account.organisationId, id, forUpdate = false))
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): PayoutBatch? {
        val query =
            batches(PAYOUT_BATCH.ORGANISATION_ID.eq(organisationId).and(PAYOUT_BATCH.ID.eq(id)))
        val row =
            if (forUpdate) query.forUpdate().of(PAYOUT_BATCH).fetchOne() else query.fetchOne()
        return row?.let { it.value1().toPayoutBatch(checkNotNull(it.value2())) }
    }

    override fun list(
        organisationId: UUID,
        status: PayoutBatchStatus?,
        page: Int,
        size: Int,
    ): PaymentPage<PayoutBatch> {
        var condition = PAYOUT_BATCH.ORGANISATION_ID.eq(organisationId)
        status?.let { condition = condition.and(PAYOUT_BATCH.STATUS.eq(it.name)) }
        return PaymentPage(
            items =
                batches(condition)
                    .orderBy(PAYOUT_BATCH.PROPOSED_AT.desc(), PAYOUT_BATCH.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.value1().toPayoutBatch(checkNotNull(it.value2())) },
            totalItems = dsl.fetchCount(PAYOUT_BATCH, condition).toLong(),
        )
    }

    override fun approvePayouts(
        batch: PayoutBatch,
        actorId: UUID,
    ): List<PayoutFileLine>? {
        val rows =
            dsl
                .select(PAYOUT_INSTRUCTION, MEMBER_PAYOUT_ACCOUNT)
                .from(PAYOUT_INSTRUCTION)
                .join(MEMBER_PAYOUT_ACCOUNT)
                .on(isAccountInUse())
                .where(inBatch(batch))
                .orderBy(PAYOUT_INSTRUCTION.PAYOUT_NUMBER)
                .forUpdate()
                .of(PAYOUT_INSTRUCTION, MEMBER_PAYOUT_ACCOUNT)
                .fetch()
        if (rows.size != batch.payoutCount) return null
        val organisation = batch.organisationId
        return rows.map { row ->
            val payout = row.value1().toPayout()
            val accountId = checkNotNull(row.value2().id)
            val beneficiary =
                cipher.open(
                    organisation,
                    MemberPayoutAccountCiphertextSource.beneficiaryContext(accountId),
                    checkNotNull(row.value2().beneficiaryEnc),
                )
            updatePayouts(
                PAYOUT_INSTRUCTION.ORGANISATION_ID
                    .eq(organisation)
                    .and(PAYOUT_INSTRUCTION.ID.eq(payout.id)),
                actorId,
                mapOf(
                    PAYOUT_INSTRUCTION.STATUS to PayoutStatus.APPROVED.name,
                    PAYOUT_INSTRUCTION.DECIDED_BY to actorId,
                    PAYOUT_INSTRUCTION.DECIDED_AT to DSL.currentOffsetDateTime(),
                    PAYOUT_INSTRUCTION.MEMBER_PAYOUT_ACCOUNT_ID to accountId,
                    PAYOUT_INSTRUCTION.BENEFICIARY_ENC to
                        cipher.seal(organisation, context(payout.id), beneficiary),
                ),
            )
            PayoutFileLine(payout.number, beneficiary, payout.amount)
        }
    }

    override fun releasePayouts(
        batch: PayoutBatch,
        actorId: UUID,
    ) {
        updatePayouts(
            inBatch(batch),
            actorId,
            mapOf(PAYOUT_INSTRUCTION.PAYOUT_BATCH_ID to null),
        )
    }

    override fun decide(
        batch: PayoutBatch,
        to: PayoutBatchStatus,
        actorId: UUID,
        reason: String?,
    ): PayoutBatch =
        write(
            batch,
            actorId,
            mapOf(
                PAYOUT_BATCH.STATUS to to.name,
                PAYOUT_BATCH.DECIDED_BY to actorId,
                PAYOUT_BATCH.DECIDED_AT to DSL.currentOffsetDateTime(),
                PAYOUT_BATCH.DECISION_REASON to reason,
                PAYOUT_BATCH.SELF_APPROVED to
                    (to == PayoutBatchStatus.APPROVED && batch.proposedBy == actorId),
            ),
        )

    override fun payoutIds(
        batch: PayoutBatch,
        status: PayoutStatus,
        limit: Int,
    ): List<UUID> =
        dsl
            .select(PAYOUT_INSTRUCTION.ID)
            .from(PAYOUT_INSTRUCTION)
            .where(inBatch(batch))
            .and(PAYOUT_INSTRUCTION.STATUS.eq(status.name))
            .orderBy(PAYOUT_INSTRUCTION.PAYOUT_NUMBER)
            .limit(limit)
            .fetch { checkNotNull(it.value1()) }

    override fun fileLines(batch: PayoutBatch): List<PayoutFileLine> =
        dsl
            .selectFrom(PAYOUT_INSTRUCTION)
            .where(inBatch(batch))
            .and(PAYOUT_INSTRUCTION.STATUS.eq(PayoutStatus.ISSUED.name))
            .orderBy(PAYOUT_INSTRUCTION.PAYOUT_NUMBER)
            .fetch { row ->
                PayoutFileLine(
                    payoutNumber = checkNotNull(row.payoutNumber),
                    beneficiary =
                        cipher.open(
                            batch.organisationId,
                            context(checkNotNull(row.id)),
                            checkNotNull(row.beneficiaryEnc),
                        ),
                    amount = checkNotNull(row.amount),
                )
            }

    override fun markExported(
        batch: PayoutBatch,
        storedObjectId: UUID,
        actorId: UUID,
    ): PayoutBatch =
        write(
            batch,
            actorId,
            mapOf(
                PAYOUT_BATCH.STATUS to PayoutBatchStatus.EXPORTED.name,
                PAYOUT_BATCH.STORED_OBJECT_ID to storedObjectId,
                PAYOUT_BATCH.EXPORTED_AT to DSL.currentOffsetDateTime(),
            ),
        )

    override fun markSettled(
        batch: PayoutBatch,
        actorId: UUID,
    ): PayoutBatch =
        write(batch, actorId, mapOf(PAYOUT_BATCH.STATUS to PayoutBatchStatus.SETTLED.name))

    /** The batches with the currency of their settlement account, which never changes. */
    private fun batches(condition: Condition) =
        dsl
            .select(PAYOUT_BATCH, SETTLEMENT_ACCOUNT.CURRENCY_CODE)
            .from(PAYOUT_BATCH)
            .join(SETTLEMENT_ACCOUNT)
            .on(SETTLEMENT_ACCOUNT.ORGANISATION_ID.eq(PAYOUT_BATCH.ORGANISATION_ID))
            .and(SETTLEMENT_ACCOUNT.ID.eq(PAYOUT_BATCH.SETTLEMENT_ACCOUNT_ID))
            .where(condition)

    private fun inBatch(batch: PayoutBatch): Condition =
        PAYOUT_INSTRUCTION.ORGANISATION_ID
            .eq(batch.organisationId)
            .and(PAYOUT_INSTRUCTION.PAYOUT_BATCH_ID.eq(batch.id))

    /** Joins a payout to its member's approved account of the payout's channel. */
    private fun isAccountInUse(): Condition =
        MEMBER_PAYOUT_ACCOUNT.ORGANISATION_ID
            .eq(PAYOUT_INSTRUCTION.ORGANISATION_ID)
            .and(MEMBER_PAYOUT_ACCOUNT.MEMBER_ID.eq(PAYOUT_INSTRUCTION.MEMBER_ID))
            .and(MEMBER_PAYOUT_ACCOUNT.CHANNEL.eq(PAYOUT_INSTRUCTION.CHANNEL))
            .and(MEMBER_PAYOUT_ACCOUNT.STATUS.eq(MemberPayoutAccountStatus.APPROVED.name))

    private fun updatePayouts(
        condition: Condition,
        actorId: UUID,
        changes: Map<Field<*>, Any?>,
    ): Int =
        dsl
            .update(PAYOUT_INSTRUCTION)
            .set(changes)
            .set(PAYOUT_INSTRUCTION.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(PAYOUT_INSTRUCTION.UPDATED_BY, actorId)
            .set(PAYOUT_INSTRUCTION.ROW_VERSION, PAYOUT_INSTRUCTION.ROW_VERSION.plus(1))
            .where(condition)
            .execute()

    /** Writes the locked [batch] and reads it back. */
    private fun write(
        batch: PayoutBatch,
        actorId: UUID,
        changes: Map<Field<*>, Any?>,
    ): PayoutBatch {
        val rows =
            dsl
                .update(PAYOUT_BATCH)
                .set(changes)
                .set(PAYOUT_BATCH.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(PAYOUT_BATCH.UPDATED_BY, actorId)
                .set(PAYOUT_BATCH.ROW_VERSION, PAYOUT_BATCH.ROW_VERSION.plus(1))
                .where(PAYOUT_BATCH.ORGANISATION_ID.eq(batch.organisationId))
                .and(PAYOUT_BATCH.ID.eq(batch.id))
                .and(PAYOUT_BATCH.ROW_VERSION.eq(batch.rowVersion))
                .execute()
        check(rows == 1) { "The locked payout batch was not written." }
        return checkNotNull(find(batch.organisationId, batch.id, forUpdate = false))
    }

    private fun context(payoutId: UUID) = PayoutCiphertextSource.beneficiaryContext(payoutId)
}
