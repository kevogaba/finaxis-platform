package com.finaxis.platform.shares.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.shares.application.product.ShareProduct
import com.finaxis.platform.shares.application.product.ShareProductVersion
import com.finaxis.platform.shares.domain.ShareClass
import com.finaxis.platform.shares.domain.ShareRefundRule
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Currency
import java.util.UUID

private const val DATE_EXAMPLE = "01-01-2027"

/** A decimal string of the stored `NUMERIC(23, 6)`; the service bounds it to the currency. */
private const val AMOUNT_PATTERN = "^\\d{1,17}(\\.\\d{1,6})?$"

/** A share product to create; its currency is the tenant's own. */
data class CreateShareProductRequest(
    @field:NotNull
    @field:Schema(example = "ORDINARY", description = "Unique in the tenant; never changes.")
    val code: String?,
    @field:NotNull
    @field:Schema(example = "Ordinary shares")
    val name: String?,
    @field:NotNull
    @field:Schema(description = "COMPULSORY: every member holds the by-laws' minimum.")
    val shareClass: ShareClass?,
)

/** The whole terms of a new version. */
data class ProposeShareProductVersionRequest(
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val effectiveFrom: LocalDate?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "20.00", description = "The price of one share, a decimal string.")
    val parValue: String?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "1000.00", description = "The least a holder pays in; may be zero.")
    val minimumPaid: String?,
    @field:NotNull
    val transferable: Boolean?,
    @field:NotNull
    val refundRule: ShareRefundRule?,
    @field:NotNull
    val seizableOnDefault: Boolean?,
    @field:NotNull
    @field:Schema(description = "An APPROVED account mapping set covering the terms' events.")
    val mappingSetId: UUID?,
    @field:Schema(
        description =
            "The regulator's approval of a higher par value or minimum: 1 to 200 characters.",
    )
    val regulatorApprovalReference: String?,
)

/** The reason of a rejection; the service requires and bounds it. */
data class ShareVersionReasonRequest(
    @field:Schema(description = "Why the version is rejected: 1 to 500 characters.")
    val reason: String?,
)

/** A share product; its terms are on its versions. */
data class ShareProductResponse(
    val id: UUID,
    val code: String,
    val name: String,
    val shareClass: ShareClass,
    val currencyCode: String,
    val createdAt: OffsetDateTime,
    val rowVersion: Long,
)

/** One version of a product's terms; the amounts are decimal strings of [currencyCode]. */
data class ShareProductVersionResponse(
    val id: UUID,
    val shareProductId: UUID,
    val versionNumber: Int,
    val status: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val effectiveFrom: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val effectiveTo: LocalDate?,
    val currencyCode: String,
    @field:Schema(example = "20.00")
    val parValue: String,
    @field:Schema(example = "1000.00")
    val minimumPaid: String,
    val transferable: Boolean,
    val refundRule: ShareRefundRule,
    val seizableOnDefault: Boolean,
    val mappingSetId: UUID,
    val regulatorApprovalReference: String?,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    val rowVersion: Long,
)

/** The response of one share product. */
internal fun ShareProduct.toResponse() =
    ShareProductResponse(
        id = id,
        code = code,
        name = name,
        shareClass = shareClass,
        currencyCode = currencyCode,
        createdAt = OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC),
        rowVersion = rowVersion,
    )

/** The response of one version. */
internal fun ShareProductVersion.toResponse() =
    ShareProductVersionResponse(
        id = id,
        shareProductId = shareProductId,
        versionNumber = versionNumber,
        status = status.name,
        effectiveFrom = terms.effectiveFrom,
        effectiveTo = effectiveTo,
        currencyCode = currencyCode,
        parValue = terms.parValue.inCurrency(currencyCode),
        minimumPaid = terms.minimumPaid.inCurrency(currencyCode),
        transferable = terms.transferable,
        refundRule = terms.refundRule,
        seizableOnDefault = terms.seizableOnDefault,
        mappingSetId = terms.mappingSetId,
        regulatorApprovalReference = terms.regulatorApprovalReference,
        proposedBy = proposedBy,
        proposedAt = OffsetDateTime.ofInstant(proposedAt, ZoneOffset.UTC),
        decidedBy = decidedBy,
        decidedAt = decidedAt?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) },
        decisionReason = decisionReason,
        rowVersion = rowVersion,
    )

/** At the currency's minor unit; a stored amount never needs rounding, so one would throw. */
private fun BigDecimal.inCurrency(currencyCode: String): String =
    setScale(Currency.getInstance(currencyCode).defaultFractionDigits).toPlainString()
