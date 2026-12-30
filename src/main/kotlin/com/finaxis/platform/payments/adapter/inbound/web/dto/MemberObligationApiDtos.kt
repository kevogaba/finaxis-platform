package com.finaxis.platform.payments.adapter.inbound.web.dto

import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.payments.application.receipt.MemberObligations
import io.swagger.v3.oas.annotations.media.Schema
import java.time.LocalDate
import java.util.UUID

/** What a member can pay; [plan] says what the amount asked about would pay. */
data class MemberObligationsResponse(
    val memberId: UUID,
    val currencyCode: String,
    val businessDate: LocalDate,
    val obligations: List<MemberObligationResponse>,
    @field:Schema(description = "Null when no amount was given.")
    val plan: ObligationPlanResponse?,
)

/** One thing the member can pay; amounts are decimal strings. */
data class MemberObligationResponse(
    val type: ObligationType,
    @field:Schema(description = "Names it, with its type, in a receipt's `split`.")
    val reference: String,
    @field:Schema(description = "What the society calls it; null when it has no name of its own.")
    val name: String?,
    val branchId: UUID,
    @field:Schema(example = "500.00", description = "Payable now; zero when nothing is.")
    val due: String,
    val dueSince: LocalDate?,
    @field:Schema(description = "The most it can take now; null for no limit known yet.")
    val accepts: String?,
)

/** What an amount would pay, in the order it is applied. */
data class ObligationPlanResponse(
    val parts: List<ObligationPlanPartResponse>,
    @field:Schema(example = "0.00", description = "What would be held for the member.")
    val held: String,
)

/** One part of a plan. */
data class ObligationPlanPartResponse(
    val type: ObligationType,
    val reference: String,
    val branchId: UUID,
    @field:Schema(example = "500.00")
    val amount: String,
)

internal fun MemberObligations.toResponse() =
    MemberObligationsResponse(
        memberId = memberId,
        currencyCode = currencyCode,
        businessDate = businessDate,
        obligations =
            open.map { (type, obligation) ->
                MemberObligationResponse(
                    type = type,
                    reference = obligation.reference,
                    name = obligation.name,
                    branchId = obligation.branchId,
                    due = obligation.due.inCurrency(currencyCode),
                    dueSince = obligation.dueSince,
                    accepts = obligation.accepts?.inCurrency(currencyCode),
                )
            },
        plan =
            plan?.let { plan ->
                ObligationPlanResponse(
                    parts =
                        plan.parts.map {
                            ObligationPlanPartResponse(
                                it.type,
                                it.reference,
                                it.branchId,
                                it.amount.inCurrency(currencyCode),
                            )
                        },
                    held = plan.held.inCurrency(currencyCode),
                )
            },
    )
