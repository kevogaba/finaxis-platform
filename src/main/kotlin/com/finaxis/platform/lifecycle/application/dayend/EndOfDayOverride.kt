package com.finaxis.platform.lifecycle.application.dayend

import com.finaxis.platform.lifecycle.domain.EndOfDayOverrideStatus
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** A request to end a business day whose checks fail, and its decision (#582). */
data class EndOfDayOverride(
    val id: UUID,
    val organisationId: UUID,
    val businessDate: LocalDate,
    /** The checks that failed when it was asked; one that fails later is not covered. */
    val failedChecks: List<String>,
    val status: EndOfDayOverrideStatus,
    val requestReason: String,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    val selfApproved: Boolean,
    val usedAt: OffsetDateTime?,
) {
    /** Whether every one of [failing] had failed when this was asked. */
    fun covers(failing: List<String>): Boolean = failedChecks.containsAll(failing)
}

/** What somebody asks to override. */
data class NewEndOfDayOverride(
    val organisationId: UUID,
    val businessDate: LocalDate,
    val failedChecks: List<String>,
    val reason: String,
    val proposedBy: UUID,
)

/** Persistence of the overrides; every statement names the organisation. */
interface EndOfDayOverrideStore {
    /** Inserts a `PENDING` override; a second one waiting for the day is a duplicate key. */
    fun insert(override: NewEndOfDayOverride): EndOfDayOverride

    /** The override, locked until the transaction ends; null when the tenant has none such. */
    fun lockById(
        organisationId: UUID,
        id: UUID,
    ): EndOfDayOverride?

    /** The override, or null when the tenant has none such. */
    fun findById(
        organisationId: UUID,
        id: UUID,
    ): EndOfDayOverride?

    /** The authorised overrides of [businessDate], used or not, newest first and locked. */
    fun lockAuthorised(
        organisationId: UUID,
        businessDate: LocalDate,
    ): List<EndOfDayOverride>

    /** Decides or withdraws a locked `PENDING` override. */
    fun decide(
        override: EndOfDayOverride,
        status: EndOfDayOverrideStatus,
        decidedBy: UUID,
        reason: String?,
    ): EndOfDayOverride

    /** Records that a day ended under a locked `APPROVED` override. */
    fun markUsed(
        override: EndOfDayOverride,
        usedBy: UUID,
    )

    /** One page, newest day first. */
    fun list(
        organisationId: UUID,
        status: EndOfDayOverrideStatus?,
        page: Int,
        size: Int,
    ): EndOfDayOverridePage
}

/** One page of overrides and the total. */
data class EndOfDayOverridePage(
    val items: List<EndOfDayOverride>,
    val totalItems: Long,
)
