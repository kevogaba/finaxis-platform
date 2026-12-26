package com.finaxis.platform.lifecycle.application.makerchecker

import com.finaxis.platform.common.application.ActorRef
import com.finaxis.platform.lifecycle.domain.MakerCheckerSwitchRequestStatus
import java.time.OffsetDateTime
import java.util.UUID

/** A request to turn one maker-checker switch off (ADR 0066). */
data class MakerCheckerSwitchRequest(
    val id: UUID,
    val organisationId: UUID,
    val settingKey: String,
    val status: MakerCheckerSwitchRequestStatus,
    val requestReason: String,
    val requestedBy: UUID,
    val requestedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    /** Who asked and who decided, among the tenant's members; only a read fills it. */
    val people: List<ActorRef>? = null,
)

/** Persistence of the switch requests; every statement names the organisation. */
interface MakerCheckerSwitchRequestStore {
    /** Inserts a `PENDING` request; a second pending one for the key is a duplicate key. */
    fun insert(
        organisationId: UUID,
        settingKey: String,
        reason: String,
        requestedBy: UUID,
    ): MakerCheckerSwitchRequest

    /** The request, locked until the transaction ends; null when the tenant has none such. */
    fun lockById(
        organisationId: UUID,
        id: UUID,
    ): MakerCheckerSwitchRequest?

    /** The request with its people's names, or null when the tenant has none such. */
    fun findById(
        organisationId: UUID,
        id: UUID,
    ): MakerCheckerSwitchRequest?

    /** Moves a locked `PENDING` request to [status]. */
    fun decide(
        request: MakerCheckerSwitchRequest,
        status: MakerCheckerSwitchRequestStatus,
        decidedBy: UUID,
        reason: String?,
    ): MakerCheckerSwitchRequest

    /** One page, newest first, with the people's names. */
    fun search(
        organisationId: UUID,
        status: MakerCheckerSwitchRequestStatus?,
        page: Int,
        size: Int,
    ): List<MakerCheckerSwitchRequest>

    /** The number of requests [search] pages over. */
    fun count(
        organisationId: UUID,
        status: MakerCheckerSwitchRequestStatus?,
    ): Long
}

/** One page of requests and the total. */
data class MakerCheckerSwitchRequestPage(
    val items: List<MakerCheckerSwitchRequest>,
    val totalItems: Long,
)
