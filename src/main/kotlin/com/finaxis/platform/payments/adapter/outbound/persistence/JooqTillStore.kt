package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.TillMovementRecord
import com.finaxis.platform.jooq.tables.records.TillRecord
import com.finaxis.platform.jooq.tables.references.TILL
import com.finaxis.platform.jooq.tables.references.TILL_MOVEMENT
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.till.NewTill
import com.finaxis.platform.payments.application.till.NewTillMovement
import com.finaxis.platform.payments.application.till.Till
import com.finaxis.platform.payments.application.till.TillFilter
import com.finaxis.platform.payments.application.till.TillMovement
import com.finaxis.platform.payments.application.till.TillSession
import com.finaxis.platform.payments.application.till.TillStore
import com.finaxis.platform.payments.domain.TillKind
import com.finaxis.platform.payments.domain.TillMovementType
import com.finaxis.platform.payments.domain.TillStatus
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/** `till` and `till_movement` (`V114`); tenant-scoped throughout. */
@Component
class JooqTillStore(
    private val dsl: DSLContext,
) : TillStore {
    override fun insert(
        organisationId: UUID,
        till: NewTill,
        currencyCode: String,
        actorId: UUID,
    ): Till {
        val now = DSL.currentOffsetDateTime()
        return dsl
            .insertInto(TILL)
            .set(TILL.ORGANISATION_ID, organisationId)
            .set(TILL.BRANCH_ID, till.branchId)
            .set(TILL.CODE, till.code)
            .set(TILL.NAME, till.name)
            .set(TILL.KIND, till.kind.name)
            .set(TILL.CURRENCY_CODE, currencyCode)
            .set(TILL.CASH_LIMIT, till.cashLimit)
            .set(TILL.STATUS, TillStatus.ACTIVE.name)
            .set(TILL.CREATED_AT, now)
            .set(TILL.CREATED_BY, actorId)
            .set(TILL.UPDATED_AT, now)
            .set(TILL.UPDATED_BY, actorId)
            .returning()
            .fetchSingle()
            .toTill()
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
    ): Till? =
        dsl
            .selectFrom(TILL)
            .where(TILL.ORGANISATION_ID.eq(organisationId))
            .and(TILL.ID.eq(id))
            .fetchOne { it.toTill() }

    override fun lock(
        organisationId: UUID,
        ids: Set<UUID>,
    ): List<Till> =
        dsl
            .selectFrom(TILL)
            .where(TILL.ORGANISATION_ID.eq(organisationId))
            .and(TILL.ID.`in`(ids))
            .orderBy(TILL.ID)
            .forUpdate()
            .fetch { it.toTill() }

    override fun list(
        organisationId: UUID,
        filter: TillFilter,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): PaymentPage<Till> {
        var condition = TILL.ORGANISATION_ID.eq(organisationId)
        visibleBranchIds?.let { condition = condition.and(TILL.BRANCH_ID.`in`(it)) }
        filter.status?.let { condition = condition.and(TILL.STATUS.eq(it.name)) }
        filter.branchId?.let { condition = condition.and(TILL.BRANCH_ID.eq(it)) }
        return PaymentPage(
            items =
                dsl
                    .selectFrom(TILL)
                    .where(condition)
                    .orderBy(TILL.CODE)
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toTill() },
            totalItems = dsl.fetchCount(TILL, condition).toLong(),
        )
    }

    override fun update(
        till: Till,
        name: String,
        cashLimit: BigDecimal?,
        actorId: UUID,
    ): Till = write(till, actorId, mapOf(TILL.NAME to name, TILL.CASH_LIMIT to cashLimit))

    override fun close(
        till: Till,
        actorId: UUID,
    ): Till = write(till, actorId, mapOf(TILL.STATUS to TillStatus.CLOSED.name))

    override fun move(
        till: Till,
        session: TillSession,
        movement: NewTillMovement,
        actorId: UUID,
    ): Till {
        dsl
            .insertInto(TILL_MOVEMENT)
            .set(TILL_MOVEMENT.ORGANISATION_ID, till.organisationId)
            .set(TILL_MOVEMENT.TILL_ID, till.id)
            .set(TILL_MOVEMENT.TILL_SESSION_ID, session.id)
            .set(TILL_MOVEMENT.MOVEMENT_TYPE, movement.type.name)
            .set(TILL_MOVEMENT.AMOUNT, movement.amount)
            .set(TILL_MOVEMENT.BUSINESS_DATE, movement.businessDate)
            .set(TILL_MOVEMENT.SOURCE_REFERENCE, movement.sourceReference)
            .set(TILL_MOVEMENT.JOURNAL_ENTRY_ID, movement.journalEntryId)
            .set(TILL_MOVEMENT.CREATED_AT, DSL.currentOffsetDateTime())
            .set(TILL_MOVEMENT.CREATED_BY, actorId)
            .execute()
        return write(
            till,
            actorId,
            mapOf(TILL.CASH_BALANCE to till.cashBalance + movement.amount),
        )
    }

    override fun movements(
        organisationId: UUID,
        sessionId: UUID,
        page: Int,
        size: Int,
    ): PaymentPage<TillMovement> {
        val condition =
            TILL_MOVEMENT.ORGANISATION_ID
                .eq(organisationId)
                .and(TILL_MOVEMENT.TILL_SESSION_ID.eq(sessionId))
        return PaymentPage(
            items =
                dsl
                    .selectFrom(TILL_MOVEMENT)
                    .where(condition)
                    .orderBy(TILL_MOVEMENT.ID)
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toMovement() },
            totalItems = dsl.fetchCount(TILL_MOVEMENT, condition).toLong(),
        )
    }

    private fun write(
        till: Till,
        actorId: UUID,
        values: Map<out Field<*>, Any?>,
    ): Till =
        checkNotNull(
            dsl
                .update(TILL)
                .set(values)
                .set(TILL.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(TILL.UPDATED_BY, actorId)
                .set(TILL.ROW_VERSION, TILL.ROW_VERSION.plus(1))
                .where(TILL.ORGANISATION_ID.eq(till.organisationId))
                .and(TILL.ID.eq(till.id))
                .and(TILL.ROW_VERSION.eq(till.rowVersion))
                .returning()
                .fetchOne(),
        ) { "The locked till was not written." }.toTill()

    private fun TillRecord.toTill() =
        Till(
            id = checkNotNull(id),
            organisationId = checkNotNull(organisationId),
            branchId = checkNotNull(branchId),
            code = checkNotNull(code),
            name = checkNotNull(name),
            kind = TillKind.valueOf(checkNotNull(kind)),
            currencyCode = checkNotNull(currencyCode),
            cashLimit = cashLimit,
            cashBalance = checkNotNull(cashBalance),
            status = TillStatus.valueOf(checkNotNull(status)),
            rowVersion = checkNotNull(rowVersion),
        )

    private fun TillMovementRecord.toMovement() =
        TillMovement(
            id = checkNotNull(id),
            tillId = checkNotNull(tillId),
            sessionId = checkNotNull(tillSessionId),
            type = TillMovementType.valueOf(checkNotNull(movementType)),
            amount = checkNotNull(amount),
            businessDate = checkNotNull(businessDate),
            sourceReference = checkNotNull(sourceReference),
            journalEntryId = checkNotNull(journalEntryId),
            createdBy = createdBy,
            createdAt = checkNotNull(createdAt).toInstant(),
        )
}
