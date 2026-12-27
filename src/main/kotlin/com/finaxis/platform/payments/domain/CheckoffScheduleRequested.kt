package com.finaxis.platform.payments.domain

import com.finaxis.platform.common.transitions.OutboxEvent
import java.util.UUID

/** The deduction schedule of an employer was asked for (#575). Identifiers only. */
data class CheckoffScheduleRequested(
    val organisationId: UUID,
    val checkoffCycleId: UUID,
    /** Which of the cycle's schedules. */
    val run: Int,
) : OutboxEvent
