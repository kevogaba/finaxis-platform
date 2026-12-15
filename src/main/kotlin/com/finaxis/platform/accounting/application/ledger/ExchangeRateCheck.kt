package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.application.observability.AccountingTelemetry
import com.finaxis.platform.accounting.application.observability.ExchangeRateCheckOutcome
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.PostingLeg
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** How a declared rate fared against the approved reference (ADR 0054 decision 4). */
enum class RateCheckOutcome {
    /** The declared rate is inside the band, the edge included. */
    WITHIN,

    /** The declared rate is outside the band. */
    OUTSIDE,

    /** The tenant enforces, and no approved daily reference is in range. */
    MISSING,

    /** The tenant has no approved default tolerance, so nothing is checked. */
    NOT_ENFORCED,
}

/**
 * A band and an age bound in force for one scope (`exchange_rate_tolerance`, ADR 0054 decision 3):
 * a declared rate may differ from the reference by [toleranceBps] basis points of it, and the
 * reference may be dated up to [maxRateAgeDays] before the posting date.
 */
data class RateTolerance(
    val toleranceBps: Int,
    val maxRateAgeDays: Int,
)

/** An approved `DAILY` reference: what one unit of a currency was worth in functional units. */
data class ReferenceRate(
    val rateDate: LocalDate,
    val functionalPerUnitRate: BigDecimal,
)

/**
 * Everything the rate check reads, taken once by the caller (ADR 0054 decision 6), so the check
 * itself is a pure function of it. A tenant **enforces** exactly when it has an approved default
 * tolerance ([defaultTolerance]); a currency's override, when it has one, replaces the default for
 * that currency. [references] holds, per currency, the approved `DAILY` row with the greatest rate
 * date on or before the posting date within the widest age bound there is
 * ([ExchangeRateCheckReader.MAX_RATE_AGE_DAYS]); the policy applies the currency's own bound.
 */
data class ExchangeRateCheckSnapshot(
    val defaultTolerance: RateTolerance?,
    val currencyTolerances: Map<String, RateTolerance> = emptyMap(),
    val references: Map<String, ReferenceRate> = emptyMap(),
) {
    /** Whether declared rates are checked at all. */
    val enforcing: Boolean get() = defaultTolerance != null

    /** The tolerance that applies to [currencyCode]: its override, else the default. */
    fun toleranceFor(currencyCode: String): RateTolerance? =
        currencyTolerances[currencyCode] ?: defaultTolerance

    /** Constants of the snapshot. */
    companion object {
        /** The snapshot of a tenant with no approved default tolerance: nothing is enforced. */
        val NOT_ENFORCING = ExchangeRateCheckSnapshot(defaultTolerance = null)
    }
}

/**
 * The read behind the rate check (ADR 0054 decision 6), one bounded read for a posting's foreign
 * currencies. Production adapter: `JooqExchangeRateCheckReader`. It runs in the caller's
 * transaction and never writes.
 */
interface ExchangeRateCheckReader {
    /**
     * The snapshot for [currencies] on [postingDate]. A tenant with no approved default tolerance
     * answers [ExchangeRateCheckSnapshot.NOT_ENFORCING] after one statement unless
     * [referencesWithoutTolerance] asks for the references anyway (the product read port wants
     * them whether or not the tenant enforces). Tolerances are read for the tenant default and for
     * each of [currencies]; references only for [currencies].
     */
    fun read(
        organisationId: UUID,
        currencies: Set<String>,
        postingDate: LocalDate,
        referencesWithoutTolerance: Boolean = false,
    ): ExchangeRateCheckSnapshot

    /** Constants of the read. */
    companion object {
        /** The widest age bound a tolerance may hold (`chk_exchange_rate_tolerance_age`). */
        const val MAX_RATE_AGE_DAYS = 31
    }
}

/**
 * A snapshot bound to one posting's date, with the hook that observes each outcome. Handed to
 * [PostingLegsPolicy.settle] (and a manual journal's submission check) by whoever read the
 * snapshot; a caller that passes none checks nothing.
 */
class DeclaredRateCheck(
    val snapshot: ExchangeRateCheckSnapshot,
    val postingDate: LocalDate,
    val observe: (RateCheckOutcome) -> Unit = {},
)

/**
 * Builds the [DeclaredRateCheck] of a journal: reads the snapshot once for the journal's foreign
 * currencies and says where the outcomes are counted. The one place the engine, the dry run, the
 * posting-rule preview and a manual journal's submission obtain their check, so none can read a
 * different snapshot than another (ADR 0054 decision 6).
 */
@Component
class DeclaredRateChecks(
    private val reader: ExchangeRateCheckReader,
    private val businessDates: AccountingBusinessDateLookup,
    private val telemetry: AccountingTelemetry,
) {
    /**
     * The check for a journal of [entryType] with [legs] in [functionalCurrency], dated
     * [postingDate] (null reads the tenant's current business date, which a preview without a
     * posting date uses; with none initialised there is nothing to date the check by). Null when
     * the entry type is exempt ([DeclaredRatePolicy.checksDeclaredRates]), when no leg is foreign,
     * or when there is no date: no read is made then.
     */
    fun forLegs(
        organisationId: UUID,
        entryType: JournalEntryType,
        legs: List<PostingLeg>,
        functionalCurrency: String,
        postingDate: LocalDate?,
    ): DeclaredRateCheck? {
        val foreign =
            legs.map { it.amount.currency }.filter { it != functionalCurrency }.toSet()
        if (!DeclaredRatePolicy.checksDeclaredRates(entryType) || foreign.isEmpty()) {
            return null
        }
        val date =
            postingDate
                ?: businessDates.currentBusinessDate(organisationId)?.businessDate
                ?: return null
        return DeclaredRateCheck(
            reader.read(organisationId, foreign, date),
            date,
        ) { telemetry.exchangeRateCheck(ExchangeRateCheckOutcome.of(it)) }
    }
}
