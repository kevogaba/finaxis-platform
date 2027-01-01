package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.finaxis.platform.lending.application.approval.LoanApprovalType
import com.finaxis.platform.lending.application.approval.PendingLoanApproval
import io.swagger.v3.oas.annotations.media.Schema
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** One record that waits for a decision, which is taken on the record's own route. */
data class PendingLoanApprovalResponse(
    val type: LoanApprovalType,
    val recordId: UUID,
    @field:Schema(
        description = "The loan or the product, or the record itself when it has no parent.",
    )
    val parentRecordId: UUID,
    @field:Schema(
        nullable = true,
        description =
            "The loan's number, the name of the product or the policy, or the date of a capital " +
                "figure. Null for an insider. It never names a member.",
        example = "L-000012",
    )
    val label: String?,
    @field:Schema(
        nullable = true,
        description =
            "What is waived, or the capacity of an insider. Null for every other type.",
        example = "PENALTY",
    )
    val kind: String?,
    @field:Schema(nullable = true)
    val memberId: UUID?,
    @field:Schema(nullable = true, description = "Null for a decision of the whole institution.")
    val branchId: UUID?,
    @field:Schema(
        nullable = true,
        description = "What is to be waived, or the capital figure. Null when it is about none.",
        example = "80000.00",
    )
    val amount: String?,
    @field:Schema(example = "KES")
    val currencyCode: String,
    val requestedBy: UUID,
    @field:Schema(description = "ISO-8601 offset date-time.")
    val requestedAt: OffsetDateTime,
) {
    override fun toString(): String = "PendingLoanApprovalResponse(recordId=$recordId)"
}

/** How many records wait for the caller's decision, in all and by type. */
data class PendingLoanApprovalCountResponse(
    val total: Long,
    @field:Schema(
        description =
            "A type the caller may decide is present, at 0 when nothing waits; one the caller " +
                "may not decide is absent.",
        example = """{"WAIVER": 2, "PRODUCT_TERMS": 0}""",
    )
    val byType: Map<LoanApprovalType, Long>,
)

/** Projects a waiting record onto its public representation. */
internal fun PendingLoanApproval.toResponse() =
    PendingLoanApprovalResponse(
        type = type,
        recordId = recordId,
        parentRecordId = parentRecordId,
        label = label,
        kind = kind,
        memberId = memberId,
        branchId = branchId,
        amount = amount?.inCurrency(currencyCode),
        currencyCode = currencyCode,
        requestedBy = requestedBy,
        requestedAt = requestedAt.atOffset(ZoneOffset.UTC),
    )
