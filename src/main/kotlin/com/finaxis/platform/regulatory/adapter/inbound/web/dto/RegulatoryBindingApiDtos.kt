package com.finaxis.platform.regulatory.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonInclude
import com.finaxis.platform.regulatory.domain.RegulatoryBindingStatus
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** The body that requests a tenant's binding to a pack (#513, row 15, ADR 0060 W3). */
data class RequestRegulatoryBindingRequest(
    @field:NotBlank
    @field:Pattern(regexp = "^[A-Z]{2}-[A-Z][A-Z0-9]{1,15}-[A-Z][A-Z0-9]{1,15}$")
    @field:Schema(
        description = "The pack's code: market, regulator and licence class.",
        example = "KE-SASRA-NWDT",
    )
    val regulatoryPackCode: String?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        type = "string",
        example = "01-01-2027",
        description = "The first day of the binding; omitted for an initial binding.",
    )
    val effectiveFrom: LocalDate? = null,
)

/** A tenant's binding to a pack (#513, rows 13, 14, 15-17). */
data class RegulatoryBindingResponse(
    @field:Schema(description = "The binding's id.")
    val id: UUID,
    @field:Schema(description = "The tenant the binding is for.")
    val organisationId: UUID,
    @field:Schema(description = "The pack bound.")
    val packId: UUID,
    @field:Schema(description = "The pack's code.")
    val regulatoryPackCode: String,
    @field:Schema(description = "The binding's status.")
    val status: RegulatoryBindingStatus,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(type = "string", description = "The first day of the binding, or null.")
    val effectiveFrom: LocalDate?,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(type = "string", description = "The last day of the binding, or null.")
    val effectiveTo: LocalDate?,
    @field:Schema(description = "The person who requested the binding.")
    val requestedBy: UUID,
    @field:Schema(description = "When the binding was requested.")
    val requestedAt: OffsetDateTime,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(
        description =
            "The person who decided the binding (approved it, or rejected it when " +
                "REJECTED), or null.",
    )
    val decidedBy: UUID?,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(description = "When the binding was decided, or null.")
    val decidedAt: OffsetDateTime?,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(description = "The reason a rejection or withdrawal gave, or null.")
    val decisionReason: String?,
)
