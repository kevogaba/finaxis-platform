package com.finaxis.platform.payments.adapter.inbound.web.dto

import com.finaxis.platform.payments.application.approval.PaymentApprovalType
import com.finaxis.platform.payments.application.approval.PendingPaymentApproval
import io.swagger.v3.oas.annotations.media.Schema
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** One record that waits for a decision, which is taken on the record's own route. */
data class PendingPaymentApprovalResponse(
    val type: PaymentApprovalType,
    val recordId: UUID,
    @field:Schema(
        nullable = true,
        description =
            "The record it is a part of: a difference's till, a reversal's receipt, a " +
                "resolution's item or a remittance's cycle. Null for every other type.",
    )
    val parentRecordId: UUID?,
    @field:Schema(
        nullable = true,
        description = "A name or number of the institution's own. It never names a member.",
        example = "Till 1 to Main vault",
    )
    val label: String?,
    @field:Schema(nullable = true)
    val memberId: UUID?,
    @field:Schema(nullable = true)
    val employerId: UUID?,
    @field:Schema(nullable = true, description = "Null for a decision of the whole institution.")
    val branchId: UUID?,
    @field:Schema(
        nullable = true,
        description =
            "The money it is about: a till's difference, below zero when it is short, and what " +
                "stays unpaid of a remittance. Null for an account.",
        example = "80000.00",
    )
    val amount: String?,
    @field:Schema(nullable = true, example = "KES")
    val currencyCode: String?,
    @field:Schema(nullable = true)
    val requestedBy: UUID?,
    @field:Schema(description = "ISO-8601 offset date-time.")
    val requestedAt: OffsetDateTime,
)

/** How many records wait for the caller's decision, in all and by type. */
data class PendingPaymentApprovalCountResponse(
    val total: Long,
    @field:Schema(
        description =
            "A type the caller may decide is present, at 0 when nothing waits; one the caller " +
                "may not decide is absent.",
        example = """{"TELLER_APPROVAL": 1, "CASH_TRANSFER": 2}""",
    )
    val byType: Map<PaymentApprovalType, Long>,
)

/** Projects a waiting record onto its public representation. */
fun PendingPaymentApproval.toResponse(): PendingPaymentApprovalResponse =
    PendingPaymentApprovalResponse(
        type = type,
        recordId = recordId,
        parentRecordId = parentRecordId,
        label = label,
        memberId = memberId,
        employerId = employerId,
        branchId = branchId,
        amount = currencyCode?.let { currency -> amount?.inCurrency(currency) },
        currencyCode = currencyCode,
        requestedBy = requestedBy,
        requestedAt = requestedAt.atOffset(ZoneOffset.UTC),
    )
