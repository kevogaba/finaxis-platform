package com.finaxis.platform.deposits.domain

import com.finaxis.platform.common.transitions.OutboxEvent
import java.util.UUID

/** The interest of a year was declared and its shares are to be worked out (#593). */
data class InterestDeclared(
    val organisationId: UUID,
    val declarationId: UUID,
) : OutboxEvent

/** A year's interest was approved and is to be posted (#593). */
data class InterestApproved(
    val organisationId: UUID,
    val declarationId: UUID,
) : OutboxEvent

/** [actorId] asked for a year's interest to be paid (#593); [requestId] tells the times apart. */
data class InterestPaymentRequested(
    val organisationId: UUID,
    val declarationId: UUID,
    val requestId: UUID,
    val actorId: UUID,
) : OutboxEvent
