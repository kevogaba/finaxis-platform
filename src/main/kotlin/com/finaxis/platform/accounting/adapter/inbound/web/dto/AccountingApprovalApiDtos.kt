package com.finaxis.platform.accounting.adapter.inbound.web.dto

import com.finaxis.platform.accounting.application.approvals.AccountingApprovalType
import com.finaxis.platform.accounting.application.approvals.PendingAccountingApproval
import com.finaxis.platform.common.web.api.ActorRefResponse
import com.finaxis.platform.common.web.api.toResponse
import io.swagger.v3.oas.annotations.media.Schema
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** One record awaiting the caller's decision, which is taken on the record's own route. */
data class PendingAccountingApprovalResponse(
    val type: AccountingApprovalType,
    val recordId: UUID,
    @field:Schema(
        nullable = true,
        description =
            "The record it is a part of: a close request's fiscal period, or a posting rule " +
                "version's rule. Null for every other type.",
    )
    val parentRecordId: UUID?,
    @field:Schema(
        description = "What the record is, in a few words. It is never built from an amount.",
        example = "Rent accrual December",
    )
    val label: String,
    @field:Schema(
        nullable = true,
        description = "Who submitted it last. Null when they are not a member of the organisation.",
    )
    val submittedBy: ActorRefResponse?,
    @field:Schema(description = "ISO-8601 offset date-time.")
    val submittedAt: OffsetDateTime,
    @field:Schema(nullable = true, description = "The branch of a manual journal that has one.")
    val branchId: UUID?,
)

/** How many records await the caller's decision, in all and by type. */
data class PendingAccountingApprovalCountResponse(
    val total: Long,
    @field:Schema(
        description =
            "A type the caller may approve is present, at 0 when nothing waits; one the caller " +
                "may not approve is absent.",
        example = """{"MANUAL_JOURNAL": 5, "EXCHANGE_RATE": 2}""",
    )
    val byType: Map<AccountingApprovalType, Long>,
)

/** Projects a pending approval onto its public representation. */
fun PendingAccountingApproval.toResponse(): PendingAccountingApprovalResponse =
    PendingAccountingApprovalResponse(
        type = type,
        recordId = recordId,
        parentRecordId = parentRecordId,
        label = label,
        submittedBy = submittedBy.toResponse(),
        submittedAt = submittedAt.atOffset(ZoneOffset.UTC),
        branchId = branchId,
    )
