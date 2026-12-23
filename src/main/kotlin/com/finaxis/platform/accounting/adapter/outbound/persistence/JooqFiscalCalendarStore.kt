package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.FiscalCalendarStore
import com.finaxis.platform.accounting.application.FiscalPeriodTail
import com.finaxis.platform.accounting.application.FiscalYearHistory
import com.finaxis.platform.accounting.application.FiscalYearSnapshot
import com.finaxis.platform.accounting.application.NewFiscalPeriod
import com.finaxis.platform.accounting.application.NewFiscalYear
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.FiscalPeriodSnapshot
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import org.jooq.DSLContext
import org.jooq.Record5
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Writes the fiscal calendar.
 *
 * Separate from [JooqFiscalPeriodStateStore] because the two answer different questions and have
 * different concurrency needs: this creates rows, that one locks and moves an existing one. Nothing
 * here takes a lock, because a row that does not exist yet has nothing to lock — the constraints
 * `V6` created are what make a concurrent double-materialisation fail rather than duplicate.
 */
@Component
class JooqFiscalCalendarStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : FiscalCalendarStore,
    FiscalYearHistory {
    override fun createYear(year: NewFiscalYear): UUID {
        val now = OffsetDateTime.now(clock)
        return dsl
            .insertInto(ACCOUNTING_FISCAL_YEAR)
            .set(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID, year.organisationId)
            .set(ACCOUNTING_FISCAL_YEAR.YEAR_CODE, year.code)
            .set(ACCOUNTING_FISCAL_YEAR.YEAR_NAME, year.name)
            .set(ACCOUNTING_FISCAL_YEAR.START_DATE, year.startDate)
            .set(ACCOUNTING_FISCAL_YEAR.END_DATE, year.endDate)
            .set(ACCOUNTING_FISCAL_YEAR.CREATED_AT, now)
            .set(ACCOUNTING_FISCAL_YEAR.CREATED_BY, year.actorId)
            .set(ACCOUNTING_FISCAL_YEAR.UPDATED_AT, now)
            .set(ACCOUNTING_FISCAL_YEAR.UPDATED_BY, year.actorId)
            .returning(ACCOUNTING_FISCAL_YEAR.ID)
            .fetchOne()
            ?.id
            ?: error("accounting_fiscal_year insert returned no identifier")
    }

    override fun createPeriod(period: NewFiscalPeriod): FiscalPeriodSnapshot {
        val now = OffsetDateTime.now(clock)
        val id =
            dsl
                .insertInto(ACCOUNTING_FISCAL_PERIOD)
                .set(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID, period.organisationId)
                .set(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID, period.fiscalYearId)
                .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NUMBER, period.number)
                .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NAME, period.name)
                .set(ACCOUNTING_FISCAL_PERIOD.START_DATE, period.startDate)
                .set(ACCOUNTING_FISCAL_PERIOD.END_DATE, period.endDate)
                .set(ACCOUNTING_FISCAL_PERIOD.STATUS, period.status.name)
                .set(ACCOUNTING_FISCAL_PERIOD.CREATED_AT, now)
                .set(ACCOUNTING_FISCAL_PERIOD.CREATED_BY, period.actorId)
                .set(ACCOUNTING_FISCAL_PERIOD.UPDATED_AT, now)
                .set(ACCOUNTING_FISCAL_PERIOD.UPDATED_BY, period.actorId)
                .returning(ACCOUNTING_FISCAL_PERIOD.ID)
                .fetchOne()
                ?.id
                ?: error("accounting_fiscal_period insert returned no identifier")

        return FiscalPeriodSnapshot(
            key = FiscalPeriodKey(period.organisationId, id),
            startDate = period.startDate,
            endDate = period.endDate,
            status = period.status,
        )
    }

    override fun findYear(
        organisationId: UUID,
        fiscalYearId: UUID,
    ): FiscalYearSnapshot? =
        selectYear()
            .where(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID.eq(organisationId))
            .and(ACCOUNTING_FISCAL_YEAR.ID.eq(fiscalYearId))
            .fetchOne()
            ?.let(::toYear)

    /**
     * `FOR UPDATE` on the year row, with the tenant predicate in the same statement as the lock.
     *
     * Tiling a year reads its last period and then inserts the next, which is a decision about a
     * set of rows. The period rows cannot be the lock (the one that matters does not exist yet), so
     * the year they belong to is: two callers appending to one year queue here and the second reads
     * the first's committed period.
     */
    override fun lockYear(
        organisationId: UUID,
        fiscalYearId: UUID,
    ): FiscalYearSnapshot? {
        requireActiveTransaction("Locking a fiscal year to divide it into periods")
        return selectYear()
            .where(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID.eq(organisationId))
            .and(ACCOUNTING_FISCAL_YEAR.ID.eq(fiscalYearId))
            .forUpdate()
            .fetchOne()
            ?.let(::toYear)
    }

    override fun findYearByCode(
        organisationId: UUID,
        code: String,
    ): FiscalYearSnapshot? =
        selectYear()
            .where(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID.eq(organisationId))
            .and(ACCOUNTING_FISCAL_YEAR.YEAR_CODE.eq(code))
            .fetchOne()
            ?.let(::toYear)

    /** Inclusive on both ends, as `ex_accounting_fiscal_year_no_overlap` is. */
    override fun findYearOverlapping(
        organisationId: UUID,
        startDate: LocalDate,
        endDate: LocalDate,
    ): FiscalYearSnapshot? =
        selectYear()
            .where(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID.eq(organisationId))
            .and(ACCOUNTING_FISCAL_YEAR.START_DATE.le(endDate))
            .and(ACCOUNTING_FISCAL_YEAR.END_DATE.ge(startDate))
            .orderBy(ACCOUNTING_FISCAL_YEAR.START_DATE.asc())
            .limit(1)
            .fetchOne()
            ?.let(::toYear)

    override fun latestYearEndBefore(
        organisationId: UUID,
        date: LocalDate,
    ): LocalDate? =
        dsl
            .select(DSL.max(ACCOUNTING_FISCAL_YEAR.END_DATE))
            .from(ACCOUNTING_FISCAL_YEAR)
            .where(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID.eq(organisationId))
            .and(ACCOUNTING_FISCAL_YEAR.END_DATE.lt(date))
            .fetchOne()
            ?.value1()

    override fun earliestYearStartingAfter(
        organisationId: UUID,
        date: LocalDate,
    ): FiscalYearSnapshot? =
        selectYear()
            .where(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID.eq(organisationId))
            .and(ACCOUNTING_FISCAL_YEAR.START_DATE.gt(date))
            .orderBy(ACCOUNTING_FISCAL_YEAR.START_DATE.asc())
            .limit(1)
            .fetchOne()
            ?.let(::toYear)

    override fun lastPeriodOf(
        organisationId: UUID,
        fiscalYearId: UUID,
    ): FiscalPeriodTail? =
        dsl
            .select(ACCOUNTING_FISCAL_PERIOD.PERIOD_NUMBER, ACCOUNTING_FISCAL_PERIOD.END_DATE)
            .from(ACCOUNTING_FISCAL_PERIOD)
            .where(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID.eq(organisationId))
            .and(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID.eq(fiscalYearId))
            .orderBy(ACCOUNTING_FISCAL_PERIOD.END_DATE.desc())
            .limit(1)
            .fetchOne()
            ?.let {
                FiscalPeriodTail(
                    number = it.value1().requireValue(),
                    endDate = it.value2().requireValue(),
                )
            }

    private fun selectYear() =
        dsl
            .select(
                ACCOUNTING_FISCAL_YEAR.ID,
                ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID,
                ACCOUNTING_FISCAL_YEAR.YEAR_CODE,
                ACCOUNTING_FISCAL_YEAR.START_DATE,
                ACCOUNTING_FISCAL_YEAR.END_DATE,
            ).from(ACCOUNTING_FISCAL_YEAR)

    private fun toYear(row: Record5<UUID?, UUID?, String?, LocalDate?, LocalDate?>) =
        FiscalYearSnapshot(
            id = row.value1().requireValue(),
            organisationId = row.value2().requireValue(),
            code = row.value3().requireValue(),
            startDate = row.value4().requireValue(),
            endDate = row.value5().requireValue(),
        )

    override fun periodsOf(
        organisationId: UUID,
        fiscalYearId: UUID,
    ): List<FiscalPeriodSnapshot> =
        dsl
            .select(
                ACCOUNTING_FISCAL_PERIOD.ID,
                ACCOUNTING_FISCAL_PERIOD.START_DATE,
                ACCOUNTING_FISCAL_PERIOD.END_DATE,
                ACCOUNTING_FISCAL_PERIOD.STATUS,
            ).from(ACCOUNTING_FISCAL_PERIOD)
            .where(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID.eq(organisationId))
            .and(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID.eq(fiscalYearId))
            .orderBy(ACCOUNTING_FISCAL_PERIOD.PERIOD_NUMBER.asc())
            .fetch()
            .map {
                FiscalPeriodSnapshot(
                    key = FiscalPeriodKey(organisationId, it.value1().requireValue()),
                    startDate = it.value2().requireValue(),
                    endDate = it.value3().requireValue(),
                    status = FiscalPeriodStatus.valueOf(it.value4().requireValue()),
                )
            }
}
