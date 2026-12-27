package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.TellerApprovalRecord
import com.finaxis.platform.jooq.tables.references.TELLER_APPROVAL
import com.finaxis.platform.jooq.tables.references.TILL
import com.finaxis.platform.jooq.tables.references.TILL_SESSION
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.teller.TellerAct
import com.finaxis.platform.payments.application.teller.TellerApproval
import com.finaxis.platform.payments.application.teller.TellerApprovalStore
import com.finaxis.platform.payments.application.till.TillSession
import com.finaxis.platform.payments.domain.TellerApprovalStatus
import com.finaxis.platform.payments.domain.TellerOperation
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** `teller_approval` (`V120`); tenant-scoped throughout. */
@Component
class JooqTellerApprovalStore(
    private val dsl: DSLContext,
) : TellerApprovalStore {
    override fun insert(
        session: TillSession,
        act: TellerAct,
        actorId: UUID,
    ): TellerApproval {
        val now = DSL.currentOffsetDateTime()
        return dsl
            .insertInto(TELLER_APPROVAL)
            .set(TELLER_APPROVAL.ORGANISATION_ID, session.organisationId)
            .set(TELLER_APPROVAL.TILL_SESSION_ID, session.id)
            .set(TELLER_APPROVAL.OPERATION, act.operation.name)
            .set(TELLER_APPROVAL.MEMBER_ID, act.memberId)
            .set(TELLER_APPROVAL.PAYOUT_INSTRUCTION_ID, act.payoutId)
            .set(TELLER_APPROVAL.AMOUNT, act.amount)
            .set(TELLER_APPROVAL.CURRENCY_CODE, act.currencyCode)
            .set(TELLER_APPROVAL.STATUS, TellerApprovalStatus.PENDING.name)
            .set(TELLER_APPROVAL.PROPOSED_BY, actorId)
            .set(TELLER_APPROVAL.PROPOSED_AT, now)
            .set(TELLER_APPROVAL.CREATED_AT, now)
            .set(TELLER_APPROVAL.CREATED_BY, actorId)
            .set(TELLER_APPROVAL.UPDATED_AT, now)
            .set(TELLER_APPROVAL.UPDATED_BY, actorId)
            .returning()
            .fetchSingle()
            .toApproval()
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): TellerApproval? {
        val query =
            dsl
                .selectFrom(TELLER_APPROVAL)
                .where(TELLER_APPROVAL.ORGANISATION_ID.eq(organisationId))
                .and(TELLER_APPROVAL.ID.eq(id))
        val row = if (forUpdate) query.forUpdate().fetchOne() else query.fetchOne()
        return row?.toApproval()
    }

    override fun list(
        organisationId: UUID,
        status: TellerApprovalStatus?,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): PaymentPage<TellerApproval> {
        val condition =
            listOfNotNull(
                TELLER_APPROVAL.ORGANISATION_ID.eq(organisationId),
                status?.let { TELLER_APPROVAL.STATUS.eq(it.name) },
                visibleBranchIds?.let(::inBranches),
            ).reduce(Condition::and)
        return PaymentPage(
            items =
                dsl
                    .selectFrom(TELLER_APPROVAL)
                    .where(condition)
                    .orderBy(TELLER_APPROVAL.PROPOSED_AT.desc(), TELLER_APPROVAL.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toApproval() },
            totalItems = dsl.fetchCount(TELLER_APPROVAL, condition).toLong(),
        )
    }

    override fun decide(
        approval: TellerApproval,
        to: TellerApprovalStatus,
        reason: String?,
        actorId: UUID,
    ): TellerApproval =
        write(
            approval,
            actorId,
            mapOf(
                TELLER_APPROVAL.STATUS to to.name,
                TELLER_APPROVAL.DECIDED_BY to actorId,
                TELLER_APPROVAL.DECIDED_AT to DSL.currentOffsetDateTime(),
                TELLER_APPROVAL.DECISION_REASON to reason,
                TELLER_APPROVAL.SELF_APPROVED to
                    (to == TellerApprovalStatus.APPROVED && actorId == approval.requestedBy),
            ),
        )

    override fun use(
        approval: TellerApproval,
        receiptId: UUID?,
        actorId: UUID,
    ): TellerApproval =
        write(
            approval,
            actorId,
            mapOf(
                TELLER_APPROVAL.STATUS to TellerApprovalStatus.USED.name,
                TELLER_APPROVAL.RECEIPT_ID to receiptId,
            ),
        )

    override fun expire(
        session: TillSession,
        actorId: UUID,
    ) {
        dsl
            .update(TELLER_APPROVAL)
            .set(TELLER_APPROVAL.STATUS, TellerApprovalStatus.EXPIRED.name)
            .set(TELLER_APPROVAL.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(TELLER_APPROVAL.UPDATED_BY, actorId)
            .set(TELLER_APPROVAL.ROW_VERSION, TELLER_APPROVAL.ROW_VERSION.plus(1))
            .where(TELLER_APPROVAL.ORGANISATION_ID.eq(session.organisationId))
            .and(TELLER_APPROVAL.TILL_SESSION_ID.eq(session.id))
            .and(
                TELLER_APPROVAL.STATUS.`in`(
                    TellerApprovalStatus.PENDING.name,
                    TellerApprovalStatus.APPROVED.name,
                ),
            ).execute()
    }

    /** Writes [changes] over the locked [approval], unless it moved since it was read. */
    private fun write(
        approval: TellerApproval,
        actorId: UUID,
        changes: Map<out Field<*>, Any?>,
    ): TellerApproval {
        val row =
            dsl
                .update(TELLER_APPROVAL)
                .set(changes)
                .set(TELLER_APPROVAL.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(TELLER_APPROVAL.UPDATED_BY, actorId)
                .set(TELLER_APPROVAL.ROW_VERSION, TELLER_APPROVAL.ROW_VERSION.plus(1))
                .where(TELLER_APPROVAL.ORGANISATION_ID.eq(approval.organisationId))
                .and(TELLER_APPROVAL.ID.eq(approval.id))
                .and(TELLER_APPROVAL.ROW_VERSION.eq(approval.rowVersion))
                .returning()
                .fetchOne()
        return checkNotNull(row) { "The locked approval was not written." }.toApproval()
    }

    private fun inBranches(branches: Set<UUID>): Condition =
        DSL.exists(
            DSL
                .selectOne()
                .from(TILL_SESSION)
                .join(TILL)
                .on(TILL.ORGANISATION_ID.eq(TILL_SESSION.ORGANISATION_ID))
                .and(TILL.ID.eq(TILL_SESSION.TILL_ID))
                .where(TILL_SESSION.ORGANISATION_ID.eq(TELLER_APPROVAL.ORGANISATION_ID))
                .and(TILL_SESSION.ID.eq(TELLER_APPROVAL.TILL_SESSION_ID))
                .and(TILL.BRANCH_ID.`in`(branches)),
        )

    private fun TellerApprovalRecord.toApproval() =
        TellerApproval(
            id = checkNotNull(id),
            organisationId = checkNotNull(organisationId),
            tillSessionId = checkNotNull(tillSessionId),
            act =
                TellerAct(
                    operation = TellerOperation.valueOf(checkNotNull(operation)),
                    memberId = checkNotNull(memberId),
                    payoutId = payoutInstructionId,
                    amount = checkNotNull(amount),
                    currencyCode = checkNotNull(currencyCode),
                ),
            receiptId = receiptId,
            status = TellerApprovalStatus.valueOf(checkNotNull(status)),
            requestedBy = checkNotNull(proposedBy),
            requestedAt = checkNotNull(proposedAt).toInstant(),
            decidedBy = decidedBy,
            decidedAt = decidedAt?.toInstant(),
            decisionReason = decisionReason,
            selfApproved = checkNotNull(selfApproved),
            rowVersion = checkNotNull(rowVersion),
        )
}
