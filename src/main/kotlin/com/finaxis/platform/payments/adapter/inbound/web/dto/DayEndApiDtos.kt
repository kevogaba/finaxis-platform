package com.finaxis.platform.payments.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.dayend.CarriedKind
import com.finaxis.platform.payments.application.dayend.CarriedSubject
import com.finaxis.platform.payments.application.dayend.DayEndCarryForward
import com.finaxis.platform.payments.application.invalid
import io.swagger.v3.oas.annotations.media.Schema
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** What stays open when the business day ends, exactly one, and why. [toString] leaves why out. */
data class CarryForwardRequest(
    @field:Schema(description = "The account whose statement is missing.")
    val settlementAccountId: UUID?,
    @field:Schema(description = "Unidentified money past its last day.")
    val suspenseItemId: UUID?,
    @field:Schema(description = "A statement difference past its last day.")
    val reconciliationExceptionId: UUID?,
    @field:Schema(example = "The bank's site is down", description = "1 to 500 characters.")
    val reason: String?,
) {
    override fun toString(): String =
        "CarryForwardRequest(settlementAccountId=$settlementAccountId, " +
            "suspenseItemId=$suspenseItemId, " +
            "reconciliationExceptionId=$reconciliationExceptionId)"
}

/** Why something stays open at the end of one business day. */
data class CarryForwardResponse(
    val id: UUID,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val businessDate: LocalDate,
    val settlementAccountId: UUID?,
    val suspenseItemId: UUID?,
    val reconciliationExceptionId: UUID?,
    @field:Schema(description = "Null in the answer of a change; the list shows it.")
    val reason: String?,
    val createdBy: UUID,
    val createdAt: OffsetDateTime,
)

internal fun CarryForwardRequest.subject(): CarriedSubject =
    listOfNotNull(
        settlementAccountId?.let { CarriedSubject(CarriedKind.STATEMENT, it) },
        suspenseItemId?.let { CarriedSubject(CarriedKind.SUSPENSE_ITEM, it) },
        reconciliationExceptionId?.let {
            CarriedSubject(CarriedKind.RECONCILIATION_EXCEPTION, it)
        },
    ).singleOrNull()
        ?: invalid(
            PaymentErrors.CARRY_FORWARD_SUBJECT,
            "Name one settlement account, suspense item or reconciliation exception.",
        )

internal fun DayEndCarryForward.toResponse(): CarryForwardResponse {
    fun idOf(kind: CarriedKind) = subject.id.takeIf { subject.kind == kind }
    return CarryForwardResponse(
        id = id,
        businessDate = businessDate,
        settlementAccountId = idOf(CarriedKind.STATEMENT),
        suspenseItemId = idOf(CarriedKind.SUSPENSE_ITEM),
        reconciliationExceptionId = idOf(CarriedKind.RECONCILIATION_EXCEPTION),
        reason = reason,
        createdBy = createdBy,
        createdAt = createdAt,
    )
}
