package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.AppropriatedDividend
import com.finaxis.platform.accounting.AppropriatedDividends
import com.finaxis.platform.accounting.domain.AppropriationLineKind
import com.finaxis.platform.accounting.domain.AppropriationStatus
import com.finaxis.platform.jooq.tables.references.SURPLUS_APPROPRIATION
import com.finaxis.platform.jooq.tables.references.SURPLUS_APPROPRIATION_LINE
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Reads the `DIVIDEND` line of a posted appropriation (#559). */
@Component
class JooqAppropriatedDividends(
    private val dsl: DSLContext,
) : AppropriatedDividends {
    override fun find(
        organisationId: UUID,
        appropriationIds: Set<UUID>,
    ): Map<UUID, AppropriatedDividend> =
        dsl
            .select(
                SURPLUS_APPROPRIATION.ID,
                SURPLUS_APPROPRIATION.YEAR_END_DATE,
                SURPLUS_APPROPRIATION.AGM_DATE,
                SURPLUS_APPROPRIATION.FUNCTIONAL_CURRENCY_CODE,
                SURPLUS_APPROPRIATION_LINE.GL_ACCOUNT_ID,
                SURPLUS_APPROPRIATION_LINE.AMOUNT,
            ).from(SURPLUS_APPROPRIATION)
            .join(SURPLUS_APPROPRIATION_LINE)
            .on(
                SURPLUS_APPROPRIATION_LINE.ORGANISATION_ID.eq(
                    SURPLUS_APPROPRIATION.ORGANISATION_ID,
                ),
            ).and(SURPLUS_APPROPRIATION_LINE.APPROPRIATION_ID.eq(SURPLUS_APPROPRIATION.ID))
            .and(SURPLUS_APPROPRIATION_LINE.KIND.eq(AppropriationLineKind.DIVIDEND.name))
            .where(SURPLUS_APPROPRIATION.ORGANISATION_ID.eq(organisationId))
            .and(SURPLUS_APPROPRIATION.ID.`in`(appropriationIds))
            .and(SURPLUS_APPROPRIATION.STATUS.eq(AppropriationStatus.POSTED.name))
            .fetch {
                AppropriatedDividend(
                    appropriationId = it.value1().requireValue(),
                    yearEndDate = it.value2().requireValue(),
                    agmDate = it.value3().requireValue(),
                    currencyCode = it.value4().requireValue(),
                    glAccountId = it.value5().requireValue(),
                    amount = it.value6().requireValue(),
                )
            }.associateBy { it.appropriationId }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun lock(
        organisationId: UUID,
        appropriationId: UUID,
    ): AppropriatedDividend? {
        dsl
            .select(SURPLUS_APPROPRIATION.ID)
            .from(SURPLUS_APPROPRIATION)
            .where(SURPLUS_APPROPRIATION.ORGANISATION_ID.eq(organisationId))
            .and(SURPLUS_APPROPRIATION.ID.eq(appropriationId))
            .forShare()
            .fetch()
        return find(organisationId, setOf(appropriationId))[appropriationId]
    }

    /**
     * Writes the row without changing it. The reversal runs `SERIALIZABLE` on a snapshot that may
     * be older than the new dividend; locking a row written since then fails with `40001`, which
     * the posting boundary retries on a fresh snapshot. A lock alone would let it pass.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun claim(
        organisationId: UUID,
        appropriationId: UUID,
    ): AppropriatedDividend? {
        dsl
            .update(SURPLUS_APPROPRIATION)
            .set(SURPLUS_APPROPRIATION.ROW_VERSION, SURPLUS_APPROPRIATION.ROW_VERSION)
            .where(SURPLUS_APPROPRIATION.ORGANISATION_ID.eq(organisationId))
            .and(SURPLUS_APPROPRIATION.ID.eq(appropriationId))
            .execute()
        return find(organisationId, setOf(appropriationId))[appropriationId]
    }
}
