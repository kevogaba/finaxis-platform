package com.finaxis.platform.deposits.adapter.inbound.web.dto

import com.finaxis.platform.deposits.application.approval.DepositApprovalType
import com.finaxis.platform.deposits.application.approval.PendingDepositApproval
import io.swagger.v3.oas.annotations.media.Schema
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** One record that waits for a decision, which is taken on the record's own route. */
data class PendingDepositApprovalResponse(
    val type: DepositApprovalType,
    val recordId: UUID,
    @field:Schema(description = "The account, or the product for terms and yearly interest.")
    val parentRecordId: UUID,
    @field:Schema(
        description = "The account's number or the product's name. It never names a member.",
        example = "S-000012",
    )
    val label: String,
    @field:Schema(
        nullable = true,
        description =
            "What an account request asks, or `YEAR` or `INTERIM` for interest. Null for every " +
                "other type.",
        example = "FREEZE",
    )
    val kind: String?,
    @field:Schema(nullable = true)
    val memberId: UUID?,
    @field:Schema(nullable = true, description = "Null for a decision of the whole institution.")
    val branchId: UUID?,
    @field:Schema(
        nullable = true,
        description =
            "The money it is about: what a legal order holds, what the unclaimed account has " +
                "now, or a year's interest before tax. Null when it is about none.",
        example = "80000.00",
    )
    val amount: String?,
    @field:Schema(example = "KES")
    val currencyCode: String,
    val requestedBy: UUID,
    @field:Schema(description = "ISO-8601 offset date-time.")
    val requestedAt: OffsetDateTime,
) {
    override fun toString(): String = "PendingDepositApprovalResponse(recordId=$recordId)"
}

/** How many records wait for the caller's decision, in all and by type. */
data class PendingDepositApprovalCountResponse(
    val total: Long,
    @field:Schema(
        description =
            "A type the caller may decide is present, at 0 when nothing waits; one the caller " +
                "may not decide is absent.",
        example = """{"SAVINGS_ACCOUNT_REQUEST": 2, "UNCLAIMED_SAVINGS": 0}""",
    )
    val byType: Map<DepositApprovalType, Long>,
)

/** Projects a waiting record onto its public representation. */
internal fun PendingDepositApproval.toResponse() =
    PendingDepositApprovalResponse(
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
