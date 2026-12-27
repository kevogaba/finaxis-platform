package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.TILL_MOVEMENT
import com.finaxis.platform.jooq.tables.references.TILL_SESSION
import com.finaxis.platform.payments.application.till.TillMovement
import com.finaxis.platform.payments.application.till.TillOpeningStore
import com.finaxis.platform.payments.domain.TillMovementType
import com.finaxis.platform.payments.domain.TillSessionStatus
import com.finaxis.platform.payments.domain.TillVarianceStatus
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/** Reads what an opening batch settles, over `till_session` and `till_movement` (`V114`). */
@Component
class JooqTillOpeningStore(
    private val dsl: DSLContext,
) : TillOpeningStore {
    override fun countedBeforeOpening(organisationId: UUID): List<UUID> =
        dsl
            .select(TILL_SESSION.ID)
            .from(TILL_SESSION)
            .where(TILL_SESSION.ORGANISATION_ID.eq(organisationId))
            .and(TILL_SESSION.STATUS.eq(TillSessionStatus.BALANCING.name))
            .and(TILL_SESSION.VARIANCE_STATUS.eq(TillVarianceStatus.PENDING.name))
            .and(TILL_SESSION.EXPECTED_CLOSING.eq(BigDecimal.ZERO))
            .andNotExists(
                dsl
                    .selectOne()
                    .from(TILL_MOVEMENT)
                    .where(TILL_MOVEMENT.ORGANISATION_ID.eq(TILL_SESSION.ORGANISATION_ID))
                    .and(TILL_MOVEMENT.TILL_ID.eq(TILL_SESSION.TILL_ID))
                    .and(TILL_MOVEMENT.MOVEMENT_TYPE.notIn(TAKEN_BACK)),
            ).orderBy(TILL_SESSION.ID)
            .fetch { checkNotNull(it.value1()) }

    override fun movementsNamed(
        organisationId: UUID,
        sourceReference: String,
    ): List<TillMovement> =
        dsl
            .selectFrom(TILL_MOVEMENT)
            .where(TILL_MOVEMENT.ORGANISATION_ID.eq(organisationId))
            .and(TILL_MOVEMENT.SOURCE_REFERENCE.eq(sourceReference))
            .orderBy(TILL_MOVEMENT.TILL_SESSION_ID)
            .fetch { it.toMovement() }

    private companion object {
        /** What an earlier opening gave and took back again; the till is still untouched. */
        val TAKEN_BACK = listOf(TillMovementType.OPENING.name, TillMovementType.REVERSAL.name)
    }
}
