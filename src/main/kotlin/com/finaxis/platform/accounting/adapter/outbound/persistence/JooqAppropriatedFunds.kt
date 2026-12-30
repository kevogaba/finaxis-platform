package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.AppropriatedFund
import com.finaxis.platform.accounting.AppropriatedFunds
import com.finaxis.platform.accounting.AppropriationPurpose
import com.finaxis.platform.accounting.domain.AppropriationLineKind
import com.finaxis.platform.accounting.domain.AppropriationStatus
import com.finaxis.platform.jooq.tables.references.SURPLUS_APPROPRIATION
import com.finaxis.platform.jooq.tables.references.SURPLUS_APPROPRIATION_LINE
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Reads what a posted appropriation set aside for one purpose (#559, #593). */
@Component
class JooqAppropriatedFunds(
    private val dsl: DSLContext,
) : AppropriatedFunds {
    override fun find(
        organisationId: UUID,
        appropriationIds: Set<UUID>,
        purpose: AppropriationPurpose,
    ): Map<UUID, AppropriatedFund> =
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
            .and(SURPLUS_APPROPRIATION_LINE.KIND.eq(purpose.line.name))
            .where(SURPLUS_APPROPRIATION.ORGANISATION_ID.eq(organisationId))
            .and(SURPLUS_APPROPRIATION.ID.`in`(appropriationIds))
            .and(SURPLUS_APPROPRIATION.STATUS.eq(AppropriationStatus.POSTED.name))
            .fetch {
                AppropriatedFund(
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
        purpose: AppropriationPurpose,
    ): AppropriatedFund? {
        dsl
            .select(SURPLUS_APPROPRIATION.ID)
            .from(SURPLUS_APPROPRIATION)
            .where(SURPLUS_APPROPRIATION.ORGANISATION_ID.eq(organisationId))
            .and(SURPLUS_APPROPRIATION.ID.eq(appropriationId))
            .forShare()
            .fetch()
        return find(organisationId, setOf(appropriationId), purpose)[appropriationId]
    }

    /**
     * Writes the row without changing it. The reversal runs `SERIALIZABLE` on a snapshot that may
     * be older than the new declaration; locking a row written since then fails with `40001`, which
     * the posting boundary retries on a fresh snapshot. A lock alone would let it pass.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun claim(
        organisationId: UUID,
        appropriationId: UUID,
        purpose: AppropriationPurpose,
    ): AppropriatedFund? {
        dsl
            .update(SURPLUS_APPROPRIATION)
            .set(SURPLUS_APPROPRIATION.ROW_VERSION, SURPLUS_APPROPRIATION.ROW_VERSION)
            .where(SURPLUS_APPROPRIATION.ORGANISATION_ID.eq(organisationId))
            .and(SURPLUS_APPROPRIATION.ID.eq(appropriationId))
            .execute()
        return find(organisationId, setOf(appropriationId), purpose)[appropriationId]
    }
}

private val AppropriationPurpose.line: AppropriationLineKind
    get() =
        when (this) {
            AppropriationPurpose.DIVIDEND -> AppropriationLineKind.DIVIDEND
            AppropriationPurpose.DEPOSIT_INTEREST -> AppropriationLineKind.DEPOSIT_INTEREST
        }
