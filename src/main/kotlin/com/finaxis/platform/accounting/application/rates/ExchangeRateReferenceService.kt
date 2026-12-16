package com.finaxis.platform.accounting.application.rates

import com.finaxis.platform.accounting.application.ledger.DeclaredRatePolicy
import com.finaxis.platform.accounting.application.ledger.ExchangeRateCheckReader
import com.finaxis.platform.accounting.application.posting.ExchangeRateReference
import com.finaxis.platform.accounting.application.posting.ReferenceExchangeRate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * The implementation of [ExchangeRateReference] (ADR 0054 decision 5): the engine's snapshot read
 * for one currency and the engine's [DeclaredRatePolicy.referenceFor], so the rate a product is
 * told to declare from is the one the engine will compare its declaration with.
 */
@Service
class ExchangeRateReferenceService(
    private val reader: ExchangeRateCheckReader,
) : ExchangeRateReference {
    @Transactional(readOnly = true)
    override fun rateFor(
        organisationId: UUID,
        currencyCode: String,
        date: LocalDate,
    ): ReferenceExchangeRate? {
        val snapshot =
            reader.read(
                organisationId,
                setOf(currencyCode),
                date,
                referencesWithoutTolerance = true,
            )
        return DeclaredRatePolicy.referenceFor(currencyCode, date, snapshot)?.let {
            ReferenceExchangeRate(currencyCode, it.rateDate, it.functionalPerUnitRate)
        }
    }
}
