package com.finaxis.platform.creditrisk.adapter.outbound.persistence

import com.finaxis.platform.creditrisk.application.guarantee.Guarantee
import com.finaxis.platform.creditrisk.application.guarantee.GuaranteeLien
import com.finaxis.platform.creditrisk.application.guarantee.GuaranteeMoneyStore
import com.finaxis.platform.creditrisk.application.guarantee.GuaranteeMovement
import com.finaxis.platform.creditrisk.domain.GuaranteeMovementType
import com.finaxis.platform.jooq.tables.references.GUARANTEE_LIEN
import com.finaxis.platform.jooq.tables.references.GUARANTEE_MOVEMENT
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** `guarantee_lien` and `guarantee_movement` (`V150`), always within one tenant. */
@Component
class JooqGuaranteeMoneyStore(
    private val dsl: DSLContext,
) : GuaranteeMoneyStore {
    override fun liens(guarantee: Guarantee): List<GuaranteeLien> =
        dsl
            .selectFrom(GUARANTEE_LIEN)
            .where(GUARANTEE_LIEN.ORGANISATION_ID.eq(guarantee.organisationId))
            .and(GUARANTEE_LIEN.GUARANTEE_ID.eq(guarantee.id))
            .orderBy(GUARANTEE_LIEN.ID)
            .fetch {
                GuaranteeLien(
                    guaranteeId = checkNotNull(it.guaranteeId),
                    depositAccountId = checkNotNull(it.depositAccountId),
                    amount = checkNotNull(it.amount),
                )
            }

    override fun movements(guarantee: Guarantee): List<GuaranteeMovement> =
        dsl
            .selectFrom(GUARANTEE_MOVEMENT)
            .where(GUARANTEE_MOVEMENT.ORGANISATION_ID.eq(guarantee.organisationId))
            .and(GUARANTEE_MOVEMENT.GUARANTEE_ID.eq(guarantee.id))
            .orderBy(GUARANTEE_MOVEMENT.ID)
            .fetch {
                GuaranteeMovement(
                    type = GuaranteeMovementType.valueOf(checkNotNull(it.movementType)),
                    amount = checkNotNull(it.amount),
                    exposureAfter = checkNotNull(it.exposureAfter),
                    valueDate = checkNotNull(it.valueDate),
                )
            }

    override fun saveLien(
        organisationId: UUID,
        lien: GuaranteeLien,
        actorId: UUID,
    ) {
        val now = DSL.currentOffsetDateTime()
        dsl
            .insertInto(GUARANTEE_LIEN)
            .set(GUARANTEE_LIEN.ORGANISATION_ID, organisationId)
            .set(GUARANTEE_LIEN.GUARANTEE_ID, lien.guaranteeId)
            .set(GUARANTEE_LIEN.DEPOSIT_ACCOUNT_ID, lien.depositAccountId)
            .set(GUARANTEE_LIEN.HOLD_REFERENCE, lien.reference)
            .set(GUARANTEE_LIEN.AMOUNT, lien.amount)
            .set(GUARANTEE_LIEN.CREATED_AT, now)
            .set(GUARANTEE_LIEN.CREATED_BY, actorId)
            .set(GUARANTEE_LIEN.UPDATED_AT, now)
            .set(GUARANTEE_LIEN.UPDATED_BY, actorId)
            .onConflict(
                GUARANTEE_LIEN.ORGANISATION_ID,
                GUARANTEE_LIEN.GUARANTEE_ID,
                GUARANTEE_LIEN.DEPOSIT_ACCOUNT_ID,
            ).doUpdate()
            .set(GUARANTEE_LIEN.AMOUNT, lien.amount)
            .set(GUARANTEE_LIEN.UPDATED_AT, now)
            .set(GUARANTEE_LIEN.UPDATED_BY, actorId)
            .set(GUARANTEE_LIEN.ROW_VERSION, GUARANTEE_LIEN.ROW_VERSION.plus(1))
            .execute()
    }

    override fun append(
        guarantee: Guarantee,
        movement: GuaranteeMovement,
        actorId: UUID,
    ) {
        dsl
            .insertInto(GUARANTEE_MOVEMENT)
            .set(GUARANTEE_MOVEMENT.ORGANISATION_ID, guarantee.organisationId)
            .set(GUARANTEE_MOVEMENT.GUARANTEE_ID, guarantee.id)
            .set(GUARANTEE_MOVEMENT.MOVEMENT_TYPE, movement.type.name)
            .set(GUARANTEE_MOVEMENT.AMOUNT, movement.amount)
            .set(GUARANTEE_MOVEMENT.EXPOSURE_AFTER, movement.exposureAfter)
            .set(GUARANTEE_MOVEMENT.VALUE_DATE, movement.valueDate)
            .set(GUARANTEE_MOVEMENT.CREATED_AT, DSL.currentOffsetDateTime())
            .set(GUARANTEE_MOVEMENT.CREATED_BY, actorId)
            .execute()
    }
}
