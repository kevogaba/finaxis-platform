package com.finaxis.platform.payments.domain

import com.finaxis.platform.common.transitions.OutboxEvent
import java.util.UUID

/** An employer's file is stored and waits to be read (#581). Identifiers only. */
data class CheckoffRemittanceUploaded(
    val organisationId: UUID,
    val checkoffRemittanceId: UUID,
) : OutboxEvent

/** The members an employer paid for are to be credited (#581). Identifiers only. */
data class CheckoffCreditingRequested(
    val organisationId: UUID,
    val checkoffRemittanceId: UUID,
    /** The row's version, so that asking again after a stop queues another job. */
    val version: Long,
) : OutboxEvent
