package com.finaxis.platform.lifecycle.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.MarketPublicHolidayRecord
import com.finaxis.platform.jooq.tables.references.MARKET_PUBLIC_HOLIDAY
import com.finaxis.platform.lifecycle.application.calendar.MAXIMUM_PAGE_SIZE
import com.finaxis.platform.lifecycle.application.calendar.MarketHoliday
import com.finaxis.platform.lifecycle.application.calendar.MarketHolidayFilter
import com.finaxis.platform.lifecycle.application.calendar.MarketHolidayStore
import com.finaxis.platform.lifecycle.application.calendar.NewMarketHoliday
import com.finaxis.platform.lifecycle.domain.MarketHolidayStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.LocalDate
import java.util.UUID

/**
 * The `market_public_holiday` adapter behind [MarketHolidayStore] (`V62`, #507).
 *
 * Writes set the timestamps to `DSL.currentOffsetDateTime()` and bump `row_version`. A rename or a
 * cancellation is guarded on `ACTIVE` in the statement, and the only columns it writes are those
 * the application role may update, so a holiday's date, market and citation cannot change.
 */
@Component
class JooqMarketHolidayStore(
    private val dsl: DSLContext,
) : MarketHolidayStore {
    override fun insert(holiday: NewMarketHoliday): MarketHoliday =
        dsl
            .insertInto(MARKET_PUBLIC_HOLIDAY)
            .set(MARKET_PUBLIC_HOLIDAY.MARKET_CODE, holiday.marketCode)
            .set(MARKET_PUBLIC_HOLIDAY.HOLIDAY_DATE, holiday.holidayDate)
            .set(MARKET_PUBLIC_HOLIDAY.NAME, holiday.name)
            .set(MARKET_PUBLIC_HOLIDAY.SOURCE_CITATION, holiday.sourceCitation)
            .set(MARKET_PUBLIC_HOLIDAY.STATUS, MarketHolidayStatus.ACTIVE.name)
            .set(MARKET_PUBLIC_HOLIDAY.CREATED_AT, DSL.currentOffsetDateTime())
            .set(MARKET_PUBLIC_HOLIDAY.CREATED_BY, holiday.actorId)
            .set(MARKET_PUBLIC_HOLIDAY.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(MARKET_PUBLIC_HOLIDAY.UPDATED_BY, holiday.actorId)
            .returning()
            .fetchSingle()
            .let(::toHoliday)

    override fun findById(id: UUID): MarketHoliday? =
        dsl
            .selectFrom(MARKET_PUBLIC_HOLIDAY)
            .where(MARKET_PUBLIC_HOLIDAY.ID.eq(id))
            .fetchOne()
            ?.let(::toHoliday)

    override fun lockById(id: UUID): MarketHoliday? {
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "Locking a market holiday requires an active transaction."
        }
        return dsl
            .selectFrom(MARKET_PUBLIC_HOLIDAY)
            .where(MARKET_PUBLIC_HOLIDAY.ID.eq(id))
            .forUpdate()
            .fetchOne()
            ?.let(::toHoliday)
    }

    override fun rename(
        id: UUID,
        name: String,
        actorId: UUID,
    ): MarketHoliday? =
        dsl
            .update(MARKET_PUBLIC_HOLIDAY)
            .set(MARKET_PUBLIC_HOLIDAY.NAME, name)
            .set(MARKET_PUBLIC_HOLIDAY.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(MARKET_PUBLIC_HOLIDAY.UPDATED_BY, actorId)
            .set(MARKET_PUBLIC_HOLIDAY.ROW_VERSION, MARKET_PUBLIC_HOLIDAY.ROW_VERSION.plus(1))
            .where(MARKET_PUBLIC_HOLIDAY.ID.eq(id))
            .and(MARKET_PUBLIC_HOLIDAY.STATUS.eq(MarketHolidayStatus.ACTIVE.name))
            .returning()
            .fetchOne()
            ?.let(::toHoliday)

    override fun cancel(
        id: UUID,
        actorId: UUID,
    ): MarketHoliday? =
        dsl
            .update(MARKET_PUBLIC_HOLIDAY)
            .set(MARKET_PUBLIC_HOLIDAY.STATUS, MarketHolidayStatus.CANCELLED.name)
            .set(MARKET_PUBLIC_HOLIDAY.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(MARKET_PUBLIC_HOLIDAY.UPDATED_BY, actorId)
            .set(MARKET_PUBLIC_HOLIDAY.ROW_VERSION, MARKET_PUBLIC_HOLIDAY.ROW_VERSION.plus(1))
            .where(MARKET_PUBLIC_HOLIDAY.ID.eq(id))
            .and(MARKET_PUBLIC_HOLIDAY.STATUS.eq(MarketHolidayStatus.ACTIVE.name))
            .returning()
            .fetchOne()
            ?.let(::toHoliday)

    override fun search(filter: MarketHolidayFilter): List<MarketHoliday> {
        require(filter.size in 1..MAXIMUM_PAGE_SIZE && filter.page >= 0) {
            "A page is non-negative and a page size is between 1 and $MAXIMUM_PAGE_SIZE."
        }
        return dsl
            .selectFrom(MARKET_PUBLIC_HOLIDAY)
            .where(filterCondition(filter))
            .orderBy(
                MARKET_PUBLIC_HOLIDAY.HOLIDAY_DATE.asc(),
                MARKET_PUBLIC_HOLIDAY.ID.asc(),
            ).limit(filter.size)
            .offset(filter.page.toLong() * filter.size)
            .fetch()
            .map(::toHoliday)
    }

    override fun count(filter: MarketHolidayFilter): Long =
        dsl.fetchCount(MARKET_PUBLIC_HOLIDAY, filterCondition(filter)).toLong()

    override fun activeDates(
        marketCode: String,
        window: ClosedRange<LocalDate>,
    ): Set<LocalDate> =
        dsl
            .select(MARKET_PUBLIC_HOLIDAY.HOLIDAY_DATE)
            .from(MARKET_PUBLIC_HOLIDAY)
            .where(MARKET_PUBLIC_HOLIDAY.MARKET_CODE.eq(marketCode))
            .and(MARKET_PUBLIC_HOLIDAY.STATUS.eq(MarketHolidayStatus.ACTIVE.name))
            .and(MARKET_PUBLIC_HOLIDAY.HOLIDAY_DATE.between(window.start, window.endInclusive))
            .fetch(MARKET_PUBLIC_HOLIDAY.HOLIDAY_DATE)
            .filterNotNull()
            .toSet()

    private fun filterCondition(filter: MarketHolidayFilter): Condition =
        DSL.and(
            listOfNotNull(
                filter.marketCode?.let { MARKET_PUBLIC_HOLIDAY.MARKET_CODE.eq(it) },
                filter.from?.let { MARKET_PUBLIC_HOLIDAY.HOLIDAY_DATE.greaterOrEqual(it) },
                filter.to?.let { MARKET_PUBLIC_HOLIDAY.HOLIDAY_DATE.lessOrEqual(it) },
                filter.status?.let { MARKET_PUBLIC_HOLIDAY.STATUS.eq(it.name) },
            ),
        )

    private fun toHoliday(row: MarketPublicHolidayRecord) =
        MarketHoliday(
            id = checkNotNull(row.id),
            marketCode = checkNotNull(row.marketCode),
            holidayDate = checkNotNull(row.holidayDate),
            name = checkNotNull(row.name),
            sourceCitation = checkNotNull(row.sourceCitation),
            status = MarketHolidayStatus.valueOf(checkNotNull(row.status)),
            createdAt = checkNotNull(row.createdAt).toInstant(),
            updatedAt = checkNotNull(row.updatedAt).toInstant(),
        )
}
