package com.finaxis.platform.accounting.adapter.inbound.web.dto

import com.finaxis.platform.accounting.application.rates.ExchangeRateSnapshot
import com.finaxis.platform.accounting.application.rates.ExchangeRateToleranceSnapshot
import com.finaxis.platform.accounting.application.rates.ProposedExchangeRate
import com.finaxis.platform.accounting.domain.ExchangeRateStatus
import com.finaxis.platform.accounting.domain.ExchangeRateToleranceStatus
import com.finaxis.platform.accounting.domain.ExchangeRateType
import com.finaxis.platform.common.application.ActorRef
import com.finaxis.platform.common.web.api.ActorRefResponse
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** The most rates one proposal carries (`ExchangeRateRefusals.MAX_BATCH`, ADR 0054 decision 8). */
const val EXCHANGE_RATE_MAX_BATCH = 100

/**
 * `NUMERIC(20, 10)` and positive, as `LegConversionPolicy.requireRate` reads it: at most 10
 * integer and 10 fractional digits once leading and trailing zeros are set aside, at least one of
 * them non-zero. Whatever this accepts the domain accepts; the service still decides.
 */
private const val EXCHANGE_RATE_PATTERN = "^(?=.*[1-9])0*\\d{1,10}(\\.\\d{1,10}0*)?$"

/** One reference rate of a proposal. */
data class ProposeExchangeRateItemRequest(
    @field:NotNull
    @field:Pattern(regexp = CURRENCY_CODE_PATTERN, message = "must be three capital letters")
    @field:Schema(example = "USD", description = "The foreign currency; never the functional one.")
    val currencyCode: String? = null,
    @field:NotNull
    val rateType: ExchangeRateType? = null,
    @field:NotNull
    @field:Schema(example = "31-08-2026", type = "string")
    val rateDate: LocalDate? = null,
    @field:NotNull
    @field:Pattern(regexp = EXCHANGE_RATE_PATTERN)
    @field:Schema(
        type = "string",
        example = "129.5",
        description =
            "Functional units per one unit of the currency: a plain decimal string, positive, " +
                "at most 10 integer and 10 fractional digits. Never rounded.",
    )
    val rate: String? = null,
)

/** Request payload that proposes 1 to 100 reference rates, all or none. */
data class ProposeExchangeRatesRequest(
    @field:NotNull
    @field:Size(min = 1, max = EXCHANGE_RATE_MAX_BATCH)
    val rates: List<@Valid ProposeExchangeRateItemRequest>? = null,
)

/** Request payload that approves 1 to 100 pending rates, all or none. */
data class ApproveExchangeRatesRequest(
    @field:NotNull
    @field:Size(min = 1, max = EXCHANGE_RATE_MAX_BATCH)
    val rateIds: List<@NotNull UUID>? = null,
)

/** Request payload that rejects 1 to 100 pending rates for one reason, all or none. */
data class RejectExchangeRatesRequest(
    @field:NotNull
    @field:Size(min = 1, max = EXCHANGE_RATE_MAX_BATCH)
    val rateIds: List<@NotNull UUID>? = null,
    @field:Schema(description = "Required, at most 500 characters; kept on each rate.")
    val reason: String? = null,
)

/**
 * Request payload of a rejection, a revocation or a retirement. The reason is optional on the wire
 * because the service owns that it is required, records its absence as a `DENIED` audit row and
 * bounds its length.
 */
data class ExchangeRateReasonRequest(
    val reason: String? = null,
)

/** Request payload that proposes a tolerance for a currency or, with none, the tenant default. */
data class ProposeExchangeRateToleranceRequest(
    @field:Pattern(regexp = CURRENCY_CODE_PATTERN, message = "must be three capital letters")
    @field:Schema(
        example = "USD",
        description = "The currency the band is for; omitted or null is the tenant default.",
    )
    val currencyCode: String? = null,
    @field:NotNull
    @field:Schema(description = "The band around the reference rate, 0 to 10000 basis points.")
    val bandBps: Int? = null,
    @field:Schema(description = "The oldest reference rate, in days, 0 to 31. Default 0.")
    val maxRateAgeDays: Int? = null,
)

/** The rates one request proposed or decided, in the order it named them. */
data class ExchangeRateBatchResponse(
    val items: List<ExchangeRateResponse>,
)

/** Public representation of one reference rate. */
data class ExchangeRateResponse(
    val id: UUID,
    val currencyCode: String,
    val functionalCurrencyCode: String,
    val rateType: ExchangeRateType,
    @field:Schema(type = "string", example = "31-08-2026")
    val rateDate: LocalDate,
    @field:Schema(
        type = "string",
        example = "129.5000000000",
        description = "Functional units per one unit of the currency, a plain decimal string.",
    )
    val rate: String,
    val source: String,
    val status: ExchangeRateStatus,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    @field:Schema(description = "The approved correction that replaced a `SUPERSEDED` rate.")
    val supersededByRateId: UUID?,
    val revokedBy: UUID?,
    val revokedAt: OffsetDateTime?,
    val revocationReason: String?,
    val rowVersion: Long,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
)

/** Public representation of one exchange-rate tolerance. */
data class ExchangeRateToleranceResponse(
    val id: UUID,
    @field:Schema(description = "The currency the band is for; null is the tenant default.")
    val currencyCode: String?,
    val bandBps: Int,
    val maxRateAgeDays: Int,
    val status: ExchangeRateToleranceStatus,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    val retiredBy: UUID?,
    val retiredAt: OffsetDateTime?,
    @field:Schema(description = "Null for a band that an approved successor replaced.")
    val retirementReason: String?,
    val rowVersion: Long,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
)

/** Projects a validated request item onto the service's proposed rate. */
fun ProposeExchangeRateItemRequest.toProposed() =
    ProposedExchangeRate(
        currencyCode = requireNotNull(currencyCode),
        rateType = requireNotNull(rateType),
        rateDate = requireNotNull(rateDate),
        rate = BigDecimal(requireNotNull(rate)),
    )

/** Projects a rate onto its public representation. */
fun ExchangeRateSnapshot.toResponse(people: Map<UUID, ActorRef>? = null) =
    ExchangeRateResponse(
        id = id,
        currencyCode = currencyCode,
        functionalCurrencyCode = functionalCurrencyCode,
        rateType = rateType,
        rateDate = rateDate,
        rate = functionalPerUnitRate.toPlainString(),
        source = source,
        status = status,
        proposedBy = proposedBy,
        proposedAt = proposedAt,
        decidedBy = decidedBy,
        decidedAt = decidedAt,
        decisionReason = decisionReason,
        supersededByRateId = supersededByRateId,
        revokedBy = revokedBy,
        revokedAt = revokedAt,
        revocationReason = revocationReason,
        rowVersion = rowVersion,
        people = people?.namesOf(personIds()),
    )

/** Whom this record names by id. */
internal fun ExchangeRateSnapshot.personIds() = listOf(proposedBy, decidedBy, revokedBy)

/** Projects a tolerance onto its public representation. */
fun ExchangeRateToleranceSnapshot.toResponse(people: Map<UUID, ActorRef>? = null) =
    ExchangeRateToleranceResponse(
        id = id,
        currencyCode = currencyCode,
        bandBps = toleranceBps,
        maxRateAgeDays = maxRateAgeDays,
        status = status,
        proposedBy = proposedBy,
        proposedAt = proposedAt,
        decidedBy = decidedBy,
        decidedAt = decidedAt,
        decisionReason = decisionReason,
        retiredBy = retiredBy,
        retiredAt = retiredAt,
        retirementReason = retirementReason,
        rowVersion = rowVersion,
        people = people?.namesOf(personIds()),
    )

/** Whom this record names by id. */
internal fun ExchangeRateToleranceSnapshot.personIds() = listOf(proposedBy, decidedBy, retiredBy)
