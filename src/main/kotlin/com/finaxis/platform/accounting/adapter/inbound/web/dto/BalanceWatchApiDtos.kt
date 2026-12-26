package com.finaxis.platform.accounting.adapter.inbound.web.dto

import com.finaxis.platform.accounting.application.watch.BalanceWatchThresholdSnapshot
import com.finaxis.platform.accounting.domain.BalanceWatchKind
import com.finaxis.platform.accounting.domain.BalanceWatchThresholdStatus
import com.finaxis.platform.common.application.ActorRef
import com.finaxis.platform.common.web.api.ActorRefResponse
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import java.time.OffsetDateTime
import java.util.UUID

/** Zero or more, at most 17 integer and 6 fractional digits: `NUMERIC(23, 6)`. */
private const val THRESHOLD_AMOUNT_PATTERN = "^\\d{1,17}(\\.\\d{1,6})?$"

/** Request payload that proposes the balance-watch threshold of one kind. */
data class ProposeBalanceWatchThresholdRequest(
    @field:NotNull
    val watchKind: BalanceWatchKind? = null,
    @field:NotNull
    @field:Pattern(regexp = THRESHOLD_AMOUNT_PATTERN)
    @field:Schema(
        type = "string",
        example = "1000.00",
        description =
            "The largest absolute balance, in the functional currency, a tagged account of the " +
                "kind may hold before the monitoring counts it: a plain decimal string, zero " +
                "or more, at most six decimals.",
    )
    val thresholdAmount: String? = null,
)

/**
 * Request payload of a rejection. The reason is optional on the wire because the service owns
 * that it is required, records its absence as a `DENIED` audit row and bounds its length.
 */
data class BalanceWatchReasonRequest(
    val reason: String? = null,
)

/** Public representation of one balance-watch threshold. */
data class BalanceWatchThresholdResponse(
    val id: UUID,
    val watchKind: BalanceWatchKind,
    @field:Schema(type = "string", example = "1000.00")
    val thresholdAmount: String,
    val status: BalanceWatchThresholdStatus,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    val rowVersion: Long,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
)

/** Projects a snapshot onto its public representation. */
fun BalanceWatchThresholdSnapshot.toResponse(people: Map<UUID, ActorRef>? = null) =
    BalanceWatchThresholdResponse(
        id = id,
        watchKind = watchKind,
        thresholdAmount = thresholdAmount.toPlainString(),
        status = status,
        proposedBy = proposedBy,
        proposedAt = proposedAt,
        decidedBy = decidedBy,
        decidedAt = decidedAt,
        decisionReason = decisionReason,
        rowVersion = rowVersion,
        people = people?.namesOf(personIds()),
    )

/** Whom this record names by id. */
internal fun BalanceWatchThresholdSnapshot.personIds() = listOf(proposedBy, decidedBy)
