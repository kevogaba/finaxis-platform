package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.FiscalCalendarQueries
import com.finaxis.platform.accounting.application.FiscalPeriodView
import com.finaxis.platform.accounting.application.FiscalYearSummary
import com.finaxis.platform.accounting.domain.FiscalCalendarPlanner
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.FiscalPeriodSnapshot
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.domain.FiscalYearStatus
import com.finaxis.platform.jooq.tables.records.AccountingFiscalPeriodRecord
import com.finaxis.platform.jooq.tables.records.AccountingFiscalYearRecord
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import org.jooq.Condition
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The fiscal calendar's listings (#363, COA-12): years with a status derived from their periods,
 * and periods in date order.
 *
 * Every statement carries the tenant predicate and a `LIMIT`. A page of years costs two
 * statements, the years and then the periods of exactly those years
 * (`idx_accounting_fiscal_period_year`), so the work is the page size times at most 53, whatever
 * the tenant's history. A tenant has tens
 * of periods in a year and a handful of years, so no index beyond the ones `V6` created is needed.
 */
@Component
class JooqFiscalCalendarQueries(
    private val dsl: DSLContext,
) : FiscalCalendarQueries {
    @Transactional(readOnly = true)
    override fun listYears(
        organisationId: UUID,
        offset: Long,
        limit: Int,
    ): List<FiscalYearSummary> {
        val years =
            dsl
                .selectFrom(ACCOUNTING_FISCAL_YEAR)
                .where(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID.eq(organisationId))
                .orderBy(ACCOUNTING_FISCAL_YEAR.START_DATE.desc())
                .limit(limit)
                .offset(offset)
                .fetch()
        if (years.isEmpty()) {
            return emptyList()
        }
        val byYear =
            dsl
                .select(
                    ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID,
                    ACCOUNTING_FISCAL_PERIOD.ID,
                    ACCOUNTING_FISCAL_PERIOD.START_DATE,
                    ACCOUNTING_FISCAL_PERIOD.END_DATE,
                    ACCOUNTING_FISCAL_PERIOD.STATUS,
                ).from(ACCOUNTING_FISCAL_PERIOD)
                .where(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID.eq(organisationId))
                .and(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID.`in`(years.map { it.id }))
                .fetch()
                .groupBy({ it.value1().requireValue() }) {
                    FiscalPeriodSnapshot(
                        key = FiscalPeriodKey(organisationId, it.value2().requireValue()),
                        startDate = it.value3().requireValue(),
                        endDate = it.value4().requireValue(),
                        status = FiscalPeriodStatus.valueOf(it.value5().requireValue()),
                    )
                }
        return years.map { year ->
            summary(year, byYear[year.id].orEmpty())
        }
    }

    @Transactional(readOnly = true)
    override fun countYears(organisationId: UUID): Long =
        dsl
            .selectCount()
            .from(ACCOUNTING_FISCAL_YEAR)
            .where(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID.eq(organisationId))
            .fetchSingle()
            .value1()
            .toLong()

    @Transactional(readOnly = true)
    override fun findYear(
        organisationId: UUID,
        fiscalYearId: UUID,
    ): FiscalYearSummary? {
        val year =
            dsl
                .selectFrom(ACCOUNTING_FISCAL_YEAR)
                .where(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID.eq(organisationId))
                .and(ACCOUNTING_FISCAL_YEAR.ID.eq(fiscalYearId))
                .fetchOne()
                ?: return null
        val periods =
            listPeriods(organisationId, fiscalYearId, null, 0, MAX_PERIODS_OF_A_YEAR).map {
                FiscalPeriodSnapshot(
                    FiscalPeriodKey(organisationId, it.id),
                    it.startDate,
                    it.endDate,
                    it.status,
                )
            }
        return summary(year, periods)
    }

    @Transactional(readOnly = true)
    override fun findPeriod(
        organisationId: UUID,
        periodId: UUID,
    ): FiscalPeriodView? =
        dsl
            .selectFrom(ACCOUNTING_FISCAL_PERIOD)
            .where(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID.eq(organisationId))
            .and(ACCOUNTING_FISCAL_PERIOD.ID.eq(periodId))
            .fetchOne()
            ?.let { toView(it) }

    @Transactional(readOnly = true)
    override fun listPeriods(
        organisationId: UUID,
        fiscalYearId: UUID?,
        status: FiscalPeriodStatus?,
        offset: Long,
        limit: Int,
    ): List<FiscalPeriodView> =
        dsl
            .selectFrom(ACCOUNTING_FISCAL_PERIOD)
            .where(filter(organisationId, fiscalYearId, status))
            .orderBy(ACCOUNTING_FISCAL_PERIOD.START_DATE.asc())
            .limit(limit)
            .offset(offset)
            .fetch()
            .map { toView(it) }

    private fun toView(row: AccountingFiscalPeriodRecord) =
        FiscalPeriodView(
            id = row.id.requireValue(),
            fiscalYearId = row.fiscalYearId.requireValue(),
            number = row.periodNumber.requireValue(),
            name = row.periodName.requireValue(),
            startDate = row.startDate.requireValue(),
            endDate = row.endDate.requireValue(),
            status = FiscalPeriodStatus.valueOf(row.status.requireValue()),
        )

    @Transactional(readOnly = true)
    override fun countPeriods(
        organisationId: UUID,
        fiscalYearId: UUID?,
        status: FiscalPeriodStatus?,
    ): Long =
        dsl
            .selectCount()
            .from(ACCOUNTING_FISCAL_PERIOD)
            .where(filter(organisationId, fiscalYearId, status))
            .fetchSingle()
            .value1()
            .toLong()

    private fun filter(
        organisationId: UUID,
        fiscalYearId: UUID?,
        status: FiscalPeriodStatus?,
    ): Condition {
        var condition = ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID.eq(organisationId)
        if (fiscalYearId != null) {
            condition = condition.and(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID.eq(fiscalYearId))
        }
        if (status != null) {
            condition = condition.and(ACCOUNTING_FISCAL_PERIOD.STATUS.eq(status.name))
        }
        return condition
    }

    private fun summary(
        year: AccountingFiscalYearRecord,
        periods: List<FiscalPeriodSnapshot>,
    ): FiscalYearSummary {
        val start = year.startDate.requireValue()
        val end = year.endDate.requireValue()
        return FiscalYearSummary(
            year.id.requireValue(),
            year.yearCode.requireValue(),
            year.yearName.requireValue(),
            start,
            end,
            FiscalYearStatus.derive(start, end, periods),
        )
    }

    private companion object {
        const val MAX_PERIODS_OF_A_YEAR = FiscalCalendarPlanner.MAX_PERIODS_PER_YEAR
    }
}
