package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.common.payments.PayoutRequest
import com.finaxis.platform.common.persistence.ReferenceSequences
import com.finaxis.platform.jooq.tables.references.PAYOUT_INSTRUCTION
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.payout.Payout
import com.finaxis.platform.payments.application.payout.PayoutFilter
import com.finaxis.platform.payments.application.payout.PayoutIssue
import com.finaxis.platform.payments.application.payout.PayoutStore
import com.finaxis.platform.payments.domain.PayoutFailureCode
import com.finaxis.platform.payments.domain.PayoutNumbers
import com.finaxis.platform.payments.domain.PayoutStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** `payout_instruction` (`V116`); tenant-scoped throughout. */
@Component
class JooqPayoutStore(
    private val dsl: DSLContext,
) : PayoutStore {
    override fun insert(
        request: PayoutRequest,
        channel: PayoutChannel,
    ): Payout {
        val sequence =
            ReferenceSequences.next(
                dsl,
                request.organisationId,
                SEQUENCE,
                OffsetDateTime.now(ZoneOffset.UTC),
            )
        val now = DSL.currentOffsetDateTime()
        return dsl
            .insertInto(PAYOUT_INSTRUCTION)
            .set(PAYOUT_INSTRUCTION.ORGANISATION_ID, request.organisationId)
            .set(PAYOUT_INSTRUCTION.PAYOUT_NUMBER, PayoutNumbers.of(sequence))
            .set(PAYOUT_INSTRUCTION.SOURCE_MODULE, request.sourceModule)
            .set(PAYOUT_INSTRUCTION.SOURCE_REFERENCE, request.sourceReference)
            .set(PAYOUT_INSTRUCTION.SOURCE_JOURNAL_ID, request.sourceJournalId)
            .set(PAYOUT_INSTRUCTION.MEMBER_ID, request.memberId)
            .set(PAYOUT_INSTRUCTION.MEMBER_RELATED_PARTY_ID, request.nomineeId)
            .set(PAYOUT_INSTRUCTION.BRANCH_ID, request.branchId)
            .set(PAYOUT_INSTRUCTION.AMOUNT, request.amount)
            .set(PAYOUT_INSTRUCTION.CURRENCY_CODE, request.currencyCode)
            .set(PAYOUT_INSTRUCTION.CHANNEL, channel.name)
            .set(PAYOUT_INSTRUCTION.TELLER_DECIDES, request.tellerDecides)
            .set(PAYOUT_INSTRUCTION.STATUS, PayoutStatus.PENDING.name)
            .set(PAYOUT_INSTRUCTION.PROPOSED_BY, request.actorId)
            .set(PAYOUT_INSTRUCTION.PROPOSED_AT, now)
            .set(PAYOUT_INSTRUCTION.CREATED_AT, now)
            .set(PAYOUT_INSTRUCTION.CREATED_BY, request.actorId)
            .set(PAYOUT_INSTRUCTION.UPDATED_AT, now)
            .set(PAYOUT_INSTRUCTION.UPDATED_BY, request.actorId)
            .returning()
            .fetchSingle()
            .toPayout()
    }

    override fun findBySource(
        organisationId: UUID,
        module: String,
        reference: String,
    ): Payout? =
        dsl
            .selectFrom(PAYOUT_INSTRUCTION)
            .where(PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(organisationId))
            .and(PAYOUT_INSTRUCTION.SOURCE_MODULE.eq(module))
            .and(PAYOUT_INSTRUCTION.SOURCE_REFERENCE.eq(reference))
            .fetchOne()
            ?.toPayout()

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): Payout? {
        val query =
            dsl
                .selectFrom(PAYOUT_INSTRUCTION)
                .where(PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(organisationId))
                .and(PAYOUT_INSTRUCTION.ID.eq(id))
        val row = if (forUpdate) query.forUpdate().fetchOne() else query.fetchOne()
        return row?.toPayout()
    }

    override fun list(
        organisationId: UUID,
        filter: PayoutFilter,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): PaymentPage<Payout> {
        val condition =
            listOfNotNull<Condition>(
                PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(organisationId),
                filter.status?.let { PAYOUT_INSTRUCTION.STATUS.eq(it.name) },
                filter.channel?.let { PAYOUT_INSTRUCTION.CHANNEL.eq(it.name) },
                filter.memberId?.let { PAYOUT_INSTRUCTION.MEMBER_ID.eq(it) },
                filter.batchId?.let { PAYOUT_INSTRUCTION.PAYOUT_BATCH_ID.eq(it) },
                filter.branchId?.let { PAYOUT_INSTRUCTION.BRANCH_ID.eq(it) },
                filter.number?.let { PAYOUT_INSTRUCTION.PAYOUT_NUMBER.eq(it) },
                visibleBranchIds?.let { PAYOUT_INSTRUCTION.BRANCH_ID.`in`(it) },
            ).reduce(Condition::and)
        return PaymentPage(
            items =
                dsl
                    .selectFrom(PAYOUT_INSTRUCTION)
                    .where(condition)
                    .orderBy(PAYOUT_INSTRUCTION.PROPOSED_AT.desc(), PAYOUT_INSTRUCTION.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toPayout() },
            totalItems = dsl.fetchCount(PAYOUT_INSTRUCTION, condition).toLong(),
        )
    }

    override fun chooseChannel(
        payout: Payout,
        channel: PayoutChannel,
        actorId: UUID,
    ): Payout = write(payout, actorId, mapOf(PAYOUT_INSTRUCTION.CHANNEL to channel.name))

    override fun markApproved(
        payout: Payout,
        actorId: UUID,
    ): Payout =
        write(
            payout,
            actorId,
            mapOf(
                PAYOUT_INSTRUCTION.STATUS to PayoutStatus.APPROVED.name,
                PAYOUT_INSTRUCTION.DECIDED_BY to actorId,
                PAYOUT_INSTRUCTION.DECIDED_AT to DSL.currentOffsetDateTime(),
            ),
        )

    override fun cancel(
        payout: Payout,
        reason: String,
        actorId: UUID,
    ): Payout =
        write(
            payout,
            actorId,
            mapOf(
                PAYOUT_INSTRUCTION.STATUS to PayoutStatus.CANCELLED.name,
                PAYOUT_INSTRUCTION.DECIDED_BY to actorId,
                PAYOUT_INSTRUCTION.DECIDED_AT to DSL.currentOffsetDateTime(),
                PAYOUT_INSTRUCTION.DECISION_REASON to reason,
            ),
        )

    override fun markIssued(
        payout: Payout,
        issue: PayoutIssue,
        actorId: UUID,
    ): Payout =
        write(
            payout,
            actorId,
            mapOf(
                PAYOUT_INSTRUCTION.STATUS to PayoutStatus.ISSUED.name,
                PAYOUT_INSTRUCTION.ISSUE_JOURNAL_ID to issue.journalId,
                PAYOUT_INSTRUCTION.SETTLEMENT_ACCOUNT_ID to issue.settlementAccountId,
                PAYOUT_INSTRUCTION.TILL_SESSION_ID to issue.tillSessionId,
            ),
        )

    override fun markConfirmed(
        payout: Payout,
        externalReference: String?,
        actorId: UUID,
    ): Payout =
        write(
            payout,
            actorId,
            mapOf(
                PAYOUT_INSTRUCTION.STATUS to PayoutStatus.CONFIRMED.name,
                PAYOUT_INSTRUCTION.EXTERNAL_REFERENCE to externalReference,
            ),
        )

    override fun markFailed(
        payout: Payout,
        failureCode: PayoutFailureCode,
        actorId: UUID,
    ): Payout =
        write(
            payout,
            actorId,
            mapOf(
                PAYOUT_INSTRUCTION.STATUS to PayoutStatus.FAILED.name,
                PAYOUT_INSTRUCTION.FAILURE_CODE to failureCode.name,
            ),
        )

    override fun isOpenFor(
        organisationId: UUID,
        memberId: UUID,
    ): Boolean =
        dsl.fetchExists(
            PAYOUT_INSTRUCTION,
            PAYOUT_INSTRUCTION.ORGANISATION_ID
                .eq(organisationId)
                .and(PAYOUT_INSTRUCTION.MEMBER_ID.eq(memberId))
                .and(PAYOUT_INSTRUCTION.STATUS.notIn(FINAL)),
        )

    /** Writes the locked [payout] and reads it back. */
    private fun write(
        payout: Payout,
        actorId: UUID,
        changes: Map<Field<*>, Any?>,
    ): Payout {
        val rows =
            dsl
                .update(PAYOUT_INSTRUCTION)
                .set(changes)
                .set(PAYOUT_INSTRUCTION.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(PAYOUT_INSTRUCTION.UPDATED_BY, actorId)
                .set(PAYOUT_INSTRUCTION.ROW_VERSION, PAYOUT_INSTRUCTION.ROW_VERSION.plus(1))
                .where(PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(payout.organisationId))
                .and(PAYOUT_INSTRUCTION.ID.eq(payout.id))
                .and(PAYOUT_INSTRUCTION.ROW_VERSION.eq(payout.rowVersion))
                .execute()
        check(rows == 1) { "The locked payout was not written." }
        return checkNotNull(find(payout.organisationId, payout.id, forUpdate = false))
    }

    private companion object {
        /** The tenant's own count of its payouts. */
        const val SEQUENCE = "PAYOUT"

        val FINAL = PayoutStatus.entries.filter { it.isFinal }.map { it.name }
    }
}
