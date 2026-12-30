package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.TillMovementRecord
import com.finaxis.platform.jooq.tables.references.PAYOUT_INSTRUCTION
import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.jooq.tables.references.TILL_MOVEMENT
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.till.TillMovement
import com.finaxis.platform.payments.application.till.TillMovementOrigin
import com.finaxis.platform.payments.application.till.TillMovementReader
import com.finaxis.platform.payments.application.till.TillMovementTotal
import com.finaxis.platform.payments.domain.TillMovementOriginType
import com.finaxis.platform.payments.domain.TillMovementType
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** Reads `till_movement` (`V114`) with what each movement was made for; tenant-scoped. */
@Component
class JooqTillMovementReader(
    private val dsl: DSLContext,
) : TillMovementReader {
    override fun movements(
        organisationId: UUID,
        sessionId: UUID,
        newestFirst: Boolean,
        page: Int,
        size: Int,
    ): PaymentPage<TillMovement> {
        val condition =
            TILL_MOVEMENT.ORGANISATION_ID
                .eq(organisationId)
                .and(TILL_MOVEMENT.TILL_SESSION_ID.eq(sessionId))
        val rows =
            dsl
                .selectFrom(TILL_MOVEMENT)
                .where(condition)
                .orderBy(if (newestFirst) TILL_MOVEMENT.ID.desc() else TILL_MOVEMENT.ID.asc())
                .limit(size)
                .offset(page.toLong() * size)
                .fetch()
        val origins = origins(organisationId, rows.map { checkNotNull(it.sourceReference) })
        return PaymentPage(
            items = rows.map { it.toMovement(origins[it.sourceReference]) },
            totalItems = dsl.fetchCount(TILL_MOVEMENT, condition).toLong(),
        )
    }

    override fun totals(
        organisationId: UUID,
        sessionId: UUID,
    ): List<TillMovementTotal> {
        val count = DSL.count()
        val amount = DSL.sum(TILL_MOVEMENT.AMOUNT)
        return dsl
            .select(TILL_MOVEMENT.MOVEMENT_TYPE, count, amount)
            .from(TILL_MOVEMENT)
            .where(TILL_MOVEMENT.ORGANISATION_ID.eq(organisationId))
            .and(TILL_MOVEMENT.TILL_SESSION_ID.eq(sessionId))
            .groupBy(TILL_MOVEMENT.MOVEMENT_TYPE)
            .fetch { (type, movements, sum) ->
                TillMovementTotal(TillMovementType.valueOf(checkNotNull(type)), movements, sum)
            }.sortedBy { it.type }
    }

    /** What [references] of one page name, by reference. */
    private fun origins(
        organisationId: UUID,
        references: List<String>,
    ): Map<String, TillMovementOrigin> {
        val named =
            references.mapNotNull { name ->
                TillMovementOriginType.of(name)?.let { name to it }
            }
        val ids = named.groupBy({ (_, origin) -> origin.first }, { (_, origin) -> origin.second })
        val facts =
            dsl
                .select(RECEIPT.ID, RECEIPT.RECEIPT_NUMBER, RECEIPT.MEMBER_ID)
                .from(RECEIPT)
                .where(RECEIPT.ORGANISATION_ID.eq(organisationId))
                .and(RECEIPT.ID.`in`(ids[TillMovementOriginType.RECEIPT].orEmpty()))
                .unionAll(
                    DSL
                        .select(
                            PAYOUT_INSTRUCTION.ID,
                            PAYOUT_INSTRUCTION.PAYOUT_NUMBER,
                            PAYOUT_INSTRUCTION.MEMBER_ID,
                        ).from(PAYOUT_INSTRUCTION)
                        .where(PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(organisationId))
                        .and(
                            PAYOUT_INSTRUCTION.ID.`in`(
                                ids[TillMovementOriginType.PAYOUT].orEmpty(),
                            ),
                        ),
                ).associate { (id, number, member) -> checkNotNull(id) to (number to member) }
        return named.associate { (name, origin) ->
            val (type, id) = origin
            name to TillMovementOrigin(type, id, facts[id]?.first, facts[id]?.second)
        }
    }
}

/** The movement a row holds. */
internal fun TillMovementRecord.toMovement(origin: TillMovementOrigin? = null) =
    TillMovement(
        id = checkNotNull(id),
        tillId = checkNotNull(tillId),
        sessionId = checkNotNull(tillSessionId),
        type = TillMovementType.valueOf(checkNotNull(movementType)),
        amount = checkNotNull(amount),
        businessDate = checkNotNull(businessDate),
        sourceReference = checkNotNull(sourceReference),
        origin = origin,
        journalEntryId = checkNotNull(journalEntryId),
        createdBy = createdBy,
        createdAt = checkNotNull(createdAt).toInstant(),
    )
