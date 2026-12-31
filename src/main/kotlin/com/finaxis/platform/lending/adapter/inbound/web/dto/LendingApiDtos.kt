package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.finaxis.platform.lending.application.capital.CoreCapitalFigure
import com.finaxis.platform.lending.application.insider.LoanInsider
import com.finaxis.platform.lending.application.policy.LoanApprovalPolicy
import com.finaxis.platform.lending.application.product.LoanProductVersion
import com.finaxis.platform.lending.application.waiver.LoanWaiver
import com.finaxis.platform.lending.domain.Decision
import com.finaxis.platform.lending.domain.LoanAmounts
import io.swagger.v3.oas.annotations.media.Schema
import java.math.BigDecimal
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** An amount as a decimal string: up to 17 digits before the point and 6 after it. */
internal const val AMOUNT_PATTERN = "^\\d{1,17}(\\.\\d{1,6})?$"

internal const val DATE_EXAMPLE = "01-02-2027"

/** The reason of a rejection; the service requires and bounds it. */
data class LendingReasonRequest(
    @field:Schema(description = "Why it is rejected: 1 to 500 characters.")
    val reason: String?,
)

/**
 * What an act of the set-up answers. It holds no typed text, because the answer is kept to replay
 * the request; the read shows the rest.
 */
data class LendingChangeResponse(
    val id: UUID,
    val status: String,
    val rowVersion: Long,
)

/** Who proposed something and who decided on it. */
data class DecisionResponse(
    val status: String,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    @field:Schema(description = "Whether the proposer approved it themselves.")
    val selfApproved: Boolean,
)

internal fun LoanApprovalPolicy.toChange() = changeOf(id, decision, rowVersion)

internal fun LoanProductVersion.toChange() = changeOf(id, decision, rowVersion)

internal fun LoanInsider.toChange() = changeOf(id, decision, rowVersion)

internal fun LoanWaiver.toChange() = changeOf(id, decision, rowVersion)

internal fun CoreCapitalFigure.toChange() = changeOf(id, decision, rowVersion)

private fun changeOf(
    id: UUID,
    decision: Decision,
    rowVersion: Long,
) = LendingChangeResponse(id = id, status = decision.status.name, rowVersion = rowVersion)

internal fun Decision.toResponse() =
    DecisionResponse(
        status = status.name,
        proposedBy = proposedBy,
        proposedAt = proposedAt.atUtc(),
        decidedBy = decidedBy,
        decidedAt = decidedAt?.atUtc(),
        decisionReason = reason,
        selfApproved = selfApproved,
    )

internal fun Instant.atUtc(): OffsetDateTime = OffsetDateTime.ofInstant(this, ZoneOffset.UTC)

/** The amount as the string a client gets, at the currency's minor unit. */
internal fun BigDecimal.inCurrency(currencyCode: String): String =
    LoanAmounts.atMinorUnit(this, currencyCode).toPlainString()
