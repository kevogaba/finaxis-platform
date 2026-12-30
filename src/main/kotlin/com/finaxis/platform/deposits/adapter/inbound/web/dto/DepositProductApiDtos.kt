package com.finaxis.platform.deposits.adapter.inbound.web.dto

import com.finaxis.platform.deposits.application.product.DepositProduct
import com.finaxis.platform.deposits.domain.DepositProductType
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

internal const val DATE_EXAMPLE = "01-01-2027"

/** A product of non-withdrawable member deposits to create, in the tenant's own currency. */
data class CreateBosaProductRequest(
    @field:NotNull
    @field:Schema(
        example = "DEPOSITS",
        description = "Unique among the tenant's deposit and savings products; never changes.",
    )
    val code: String?,
    @field:NotNull
    @field:Schema(example = "Member deposits")
    val name: String?,
)

/** A savings or term deposit product to create, in the tenant's own currency. */
data class CreateSavingsProductRequest(
    @field:NotNull
    @field:Schema(
        example = "SAVINGS",
        description = "Unique among the tenant's deposit and savings products; never changes.",
    )
    val code: String?,
    @field:NotNull
    @field:Schema(example = "Ordinary savings")
    val name: String?,
    @field:NotNull
    @field:Schema(description = "Any type but MEMBER_DEPOSIT, which is not a savings product.")
    val productType: DepositProductType?,
)

/** The reason of a rejection; the service requires and bounds it. */
data class DepositVersionReasonRequest(
    @field:Schema(description = "Why the version is rejected: 1 to 500 characters.")
    val reason: String?,
)

/** A deposit or savings product; its terms are on its versions. */
data class DepositProductResponse(
    val id: UUID,
    val code: String,
    val name: String,
    val productType: DepositProductType,
    val currencyCode: String,
    val createdAt: OffsetDateTime,
    val rowVersion: Long,
)

/** The response of one product. */
internal fun DepositProduct.toResponse() =
    DepositProductResponse(
        id = id,
        code = code,
        name = name,
        productType = type,
        currencyCode = currencyCode,
        createdAt = createdAt.atUtc(),
        rowVersion = rowVersion,
    )

/** A stored moment as the API states it. */
internal fun Instant.atUtc(): OffsetDateTime = OffsetDateTime.ofInstant(this, ZoneOffset.UTC)
