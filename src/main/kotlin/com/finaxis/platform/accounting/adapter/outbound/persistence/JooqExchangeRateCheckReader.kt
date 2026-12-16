package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.ledger.ExchangeRateCheckReader
import com.finaxis.platform.accounting.application.ledger.ExchangeRateCheckSnapshot
import com.finaxis.platform.accounting.application.ledger.RateTolerance
import com.finaxis.platform.accounting.application.ledger.ReferenceRate
import com.finaxis.platform.accounting.domain.ExchangeRateStatus
import com.finaxis.platform.accounting.domain.ExchangeRateToleranceStatus
import com.finaxis.platform.accounting.domain.ExchangeRateType
import com.finaxis.platform.jooq.tables.references.EXCHANGE_RATE
import com.finaxis.platform.jooq.tables.references.EXCHANGE_RATE_TOLERANCE
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * The jOOQ adapter behind [ExchangeRateCheckReader] (ADR 0054 decision 6): the rate check's
 * snapshot in at most two bounded statements, both tenant-scoped, over `APPROVED` rows only.
 *
 * The tolerance statement reads the approved rows of the tenant default and of the requested
 * currencies (`uq_exchange_rate_tolerance_approved` allows one per scope). The reference statement
 * reads the approved `DAILY` rows of the requested currencies dated in the window of the widest age
 * bound ending on the posting date, through the partial unique index
 * `uq_exchange_rate_approved` (`WHERE status = 'APPROVED'`), newest
 * first; at most one row per date exists, so a currency yields at most
 * [ExchangeRateCheckReader.MAX_RATE_AGE_DAYS] + 1 rows and the first is the one in force. The
 * statements are jOOQ DSL, not hand-written SQL, so the schema-qualification rule does not apply.
 */
@Component
class JooqExchangeRateCheckReader(
    private val dsl: DSLContext,
) : ExchangeRateCheckReader {
    override fun read(
        organisationId: UUID,
        currencies: Set<String>,
        postingDate: LocalDate,
        referencesWithoutTolerance: Boolean,
    ): ExchangeRateCheckSnapshot {
        val tolerances = tolerances(organisationId, currencies)
        val default = tolerances[null]
        if (default == null && !referencesWithoutTolerance) {
            return ExchangeRateCheckSnapshot.NOT_ENFORCING
        }
        return ExchangeRateCheckSnapshot(
            defaultTolerance = default,
            currencyTolerances =
                tolerances.entries
                    .mapNotNull { (k, v) ->
                        k?.let { it to v }
                    }.toMap(),
            references = references(organisationId, currencies, postingDate),
        )
    }

    /** The approved band of each scope: null keys the tenant default. */
    private fun tolerances(
        organisationId: UUID,
        currencies: Set<String>,
    ): Map<String?, RateTolerance> =
        dsl
            .select(
                EXCHANGE_RATE_TOLERANCE.CURRENCY_CODE,
                EXCHANGE_RATE_TOLERANCE.TOLERANCE_BPS,
                EXCHANGE_RATE_TOLERANCE.MAX_RATE_AGE_DAYS,
            ).from(EXCHANGE_RATE_TOLERANCE)
            .where(EXCHANGE_RATE_TOLERANCE.ORGANISATION_ID.eq(organisationId))
            .and(EXCHANGE_RATE_TOLERANCE.STATUS.eq(ExchangeRateToleranceStatus.APPROVED.name))
            .and(
                EXCHANGE_RATE_TOLERANCE.CURRENCY_CODE
                    .isNull
                    .or(EXCHANGE_RATE_TOLERANCE.CURRENCY_CODE.`in`(currencies)),
            ).fetch()
            .associate {
                it[EXCHANGE_RATE_TOLERANCE.CURRENCY_CODE] to
                    RateTolerance(
                        toleranceBps = checkNotNull(it[EXCHANGE_RATE_TOLERANCE.TOLERANCE_BPS]),
                        maxRateAgeDays =
                            checkNotNull(
                                it[EXCHANGE_RATE_TOLERANCE.MAX_RATE_AGE_DAYS],
                            ),
                    )
            }

    /** The newest approved `DAILY` reference of each currency in the widest age window. */
    private fun references(
        organisationId: UUID,
        currencies: Set<String>,
        postingDate: LocalDate,
    ): Map<String, ReferenceRate> {
        val earliest = postingDate.minusDays(ExchangeRateCheckReader.MAX_RATE_AGE_DAYS.toLong())
        val newestFirst =
            dsl
                .select(
                    EXCHANGE_RATE.CURRENCY_CODE,
                    EXCHANGE_RATE.RATE_DATE,
                    EXCHANGE_RATE.FUNCTIONAL_PER_UNIT_RATE,
                ).from(EXCHANGE_RATE)
                .where(EXCHANGE_RATE.ORGANISATION_ID.eq(organisationId))
                .and(EXCHANGE_RATE.CURRENCY_CODE.`in`(currencies))
                .and(EXCHANGE_RATE.RATE_TYPE.eq(ExchangeRateType.DAILY.name))
                .and(EXCHANGE_RATE.STATUS.eq(ExchangeRateStatus.APPROVED.name))
                .and(EXCHANGE_RATE.RATE_DATE.between(earliest, postingDate))
                .orderBy(EXCHANGE_RATE.RATE_DATE.desc())
                .fetch()
        return newestFirst
            .groupBy { checkNotNull(it[EXCHANGE_RATE.CURRENCY_CODE]) }
            .mapValues { (_, rows) ->
                val newest = rows.first()
                ReferenceRate(
                    rateDate = checkNotNull(newest[EXCHANGE_RATE.RATE_DATE]),
                    functionalPerUnitRate =
                        checkNotNull(newest[EXCHANGE_RATE.FUNCTIONAL_PER_UNIT_RATE]),
                )
            }
    }
}
