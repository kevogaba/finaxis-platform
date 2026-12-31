package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.finaxis.platform.lending.application.product.CreateLoanProductCommand
import com.finaxis.platform.lending.application.product.LoanProduct
import com.finaxis.platform.lending.application.product.LoanProductOverview
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import java.util.UUID

/** A new loan product; its terms are proposed as versions. */
data class CreateLoanProductRequest(
    @field:NotNull
    @field:Schema(example = "DEVELOPMENT", description = "Unique in the tenant; never changes.")
    val code: String?,
    @field:NotNull
    @field:Schema(example = "Development loan")
    val name: String?,
) {
    internal fun toCommand() =
        CreateLoanProductCommand(code = checkNotNull(code), name = checkNotNull(name))
}

/** The identity of a created product; the read shows the rest. */
data class LoanProductCreatedResponse(
    val id: UUID,
)

/** A loan product. */
data class LoanProductResponse(
    val id: UUID,
    val code: String,
    val name: String,
    val currencyCode: String,
    @field:Schema(description = "The version in force on the business date, if any.")
    val versionInForceId: UUID?,
    @field:Schema(description = "The version that waits for a decision, if any.")
    val pendingVersionId: UUID?,
)

internal fun LoanProduct.toCreated() = LoanProductCreatedResponse(id)

internal fun LoanProductOverview.toResponse() =
    LoanProductResponse(
        id = product.id,
        code = product.code,
        name = product.name,
        currencyCode = product.currencyCode,
        versionInForceId = versionInForceId,
        pendingVersionId = pendingVersionId,
    )
