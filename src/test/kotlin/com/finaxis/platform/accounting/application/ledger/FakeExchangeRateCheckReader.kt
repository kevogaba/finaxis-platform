package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.application.observability.AccountingTelemetry
import java.time.LocalDate
import java.util.UUID

/**
 * An in-memory [ExchangeRateCheckReader]: answers [snapshot] for every tenant and records what it
 * was asked, so a test can say how many reads a posting made and for which currencies.
 */
internal class FakeExchangeRateCheckReader(
    var snapshot: ExchangeRateCheckSnapshot = ExchangeRateCheckSnapshot.NOT_ENFORCING,
) : ExchangeRateCheckReader {
    /** Every read, as (currencies, posting date). */
    val reads = mutableListOf<Pair<Set<String>, LocalDate>>()

    override fun read(
        organisationId: UUID,
        currencies: Set<String>,
        postingDate: LocalDate,
        referencesWithoutTolerance: Boolean,
    ): ExchangeRateCheckSnapshot {
        reads += currencies to postingDate
        return snapshot
    }
}

/** A [DeclaredRateChecks] over a tenant that enforces nothing, for suites that do not care. */
internal fun notEnforcingRateChecks(
    businessDates: AccountingBusinessDateLookup,
    telemetry: AccountingTelemetry = AccountingTelemetry.disabled(),
) = DeclaredRateChecks(FakeExchangeRateCheckReader(), businessDates, telemetry)
