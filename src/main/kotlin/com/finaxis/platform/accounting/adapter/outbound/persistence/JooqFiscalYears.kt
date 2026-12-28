package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.FiscalYearState
import com.finaxis.platform.accounting.FiscalYears
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.FiscalPeriodSnapshot
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.domain.FiscalYearStatus
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Reads a fiscal year with its periods for another module (#593). */
@Component
class JooqFiscalYears(
    private val dsl: DSLContext,
) : FiscalYears {
    /**
     * Writes the last period without changing it, as `JooqAppropriatedFunds.claim` does its row:
     * a `SERIALIZABLE` close whose snapshot is older then fails with `40001` and is run again.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun claim(
        organisationId: UUID,
        fiscalYearId: UUID,
    ): FiscalYearState? {
        val (start, end) =
            dsl
                .select(ACCOUNTING_FISCAL_YEAR.START_DATE, ACCOUNTING_FISCAL_YEAR.END_DATE)
                .from(ACCOUNTING_FISCAL_YEAR)
                .where(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID.eq(organisationId))
                .and(ACCOUNTING_FISCAL_YEAR.ID.eq(fiscalYearId))
                .fetchOne { it.value1().requireValue() to it.value2().requireValue() }
                ?: return null
        val ofYear =
            ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID
                .eq(organisationId)
                .and(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID.eq(fiscalYearId))
        dsl
            .update(ACCOUNTING_FISCAL_PERIOD)
            .set(ACCOUNTING_FISCAL_PERIOD.ROW_VERSION, ACCOUNTING_FISCAL_PERIOD.ROW_VERSION)
            .where(ofYear)
            .and(ACCOUNTING_FISCAL_PERIOD.END_DATE.eq(end))
            .execute()
        val periods =
            dsl
                .select(
                    ACCOUNTING_FISCAL_PERIOD.ID,
                    ACCOUNTING_FISCAL_PERIOD.START_DATE,
                    ACCOUNTING_FISCAL_PERIOD.END_DATE,
                    ACCOUNTING_FISCAL_PERIOD.STATUS,
                ).from(ACCOUNTING_FISCAL_PERIOD)
                .where(ofYear)
                .fetch {
                    FiscalPeriodSnapshot(
                        key = FiscalPeriodKey(organisationId, it.value1().requireValue()),
                        startDate = it.value2().requireValue(),
                        endDate = it.value3().requireValue(),
                        status = FiscalPeriodStatus.valueOf(it.value4().requireValue()),
                    )
                }
        return FiscalYearState(
            fiscalYearId,
            start,
            end,
            closed = FiscalYearStatus.derive(start, end, periods).closed,
        )
    }
}
