package com.finaxis.platform.shares.domain

import com.finaxis.platform.common.transitions.OutboxEvent
import java.util.UUID

/** A draft dividend asks for its computation number [run] (#559). */
data class DividendComputationRequested(
    val organisationId: UUID,
    val declarationId: UUID,
    val run: Int,
) : OutboxEvent

/** [actorId] had a posted dividend paid out; [requestId] tells one time from the next (#564). */
data class DividendPayoutRequested(
    val organisationId: UUID,
    val declarationId: UUID,
    val requestId: UUID,
    val actorId: UUID,
) : OutboxEvent

/** A dividend was approved and is to be posted (#562). */
data class DividendApproved(
    val organisationId: UUID,
    val declarationId: UUID,
) : OutboxEvent
