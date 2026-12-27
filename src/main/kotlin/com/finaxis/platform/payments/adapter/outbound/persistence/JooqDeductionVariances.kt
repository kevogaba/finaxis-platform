package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.common.payments.DeductionVariance
import com.finaxis.platform.common.payments.DeductionVarianceKind
import com.finaxis.platform.common.payments.DeductionVariances
import com.finaxis.platform.jooq.tables.references.CHECKOFF_CYCLE
import com.finaxis.platform.jooq.tables.references.CHECKOFF_REMITTANCE
import com.finaxis.platform.jooq.tables.references.CHECKOFF_REMITTANCE_LINE
import com.finaxis.platform.payments.domain.CheckoffRemittanceStatus
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** Answers [DeductionVariances] from the credited remittances (`V123`). */
@Component
class JooqDeductionVariances(
    private val dsl: DSLContext,
) : DeductionVariances {
    override fun of(
        organisationId: UUID,
        memberId: UUID,
        from: LocalDate,
    ): List<DeductionVariance> {
        val line = CHECKOFF_REMITTANCE_LINE
        return dsl
            .select(CHECKOFF_CYCLE, line)
            .distinctOn(CHECKOFF_CYCLE.PERIOD, CHECKOFF_CYCLE.ID)
            .from(line)
            .join(CHECKOFF_REMITTANCE)
            .on(CHECKOFF_REMITTANCE.ORGANISATION_ID.eq(line.ORGANISATION_ID))
            .and(CHECKOFF_REMITTANCE.ID.eq(line.CHECKOFF_REMITTANCE_ID))
            .join(CHECKOFF_CYCLE)
            .on(CHECKOFF_CYCLE.ORGANISATION_ID.eq(CHECKOFF_REMITTANCE.ORGANISATION_ID))
            .and(CHECKOFF_CYCLE.ID.eq(CHECKOFF_REMITTANCE.CHECKOFF_CYCLE_ID))
            .where(line.ORGANISATION_ID.eq(organisationId))
            .and(line.MEMBER_ID.eq(memberId))
            .and(CHECKOFF_REMITTANCE.STATUS.eq(CheckoffRemittanceStatus.CREDITED.name))
            .and(CHECKOFF_CYCLE.PERIOD.ge(from))
            .orderBy(
                CHECKOFF_CYCLE.PERIOD.desc(),
                CHECKOFF_CYCLE.ID,
                CHECKOFF_REMITTANCE.ID.desc(),
            ).fetch { checkNotNull(it.value1()).toCycle() to checkNotNull(it.value2()) }
            .mapNotNull { (cycle, last) ->
                KINDS[last.varianceKind]?.let { kind ->
                    DeductionVariance(
                        employerId = cycle.employerId,
                        period = cycle.period,
                        kind = kind,
                        expected = checkNotNull(last.expectedAmount),
                        credited = checkNotNull(last.amount) - checkNotNull(last.unpaidAmount),
                        currencyCode = cycle.currencyCode,
                    )
                }
            }
    }

    private companion object {
        /** `NONE` differs in nothing, and nobody is asked about somebody unknown. */
        val KINDS = DeductionVarianceKind.entries.associateBy { it.name }
    }
}
