package com.finaxis.platform.payments.application.till

import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.domain.CashTransferStatus
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** Cash a person asks to move from the till they hold to another. */
data class NewCashTransfer(
    val fromTillId: UUID,
    val toTillId: UUID,
    val amount: BigDecimal,
    val reason: String?,
) {
    /** Shows the tills only. */
    override fun toString(): String = "NewCashTransfer(from=$fromTillId, to=$toTillId)"
}

/** Who decided a transfer, and when. */
data class CashTransferDecision(
    val by: UUID,
    val at: Instant,
    val reason: String?,
    val selfApproved: Boolean,
)

/** Who received a transfer, and the journal that posted it in the receiving branch. */
data class CashTransferReceipt(
    val by: UUID,
    val at: Instant,
    val journalEntryId: UUID,
)

/** Who called an approved transfer off, and why. */
data class CashTransferCancellation(
    val by: UUID,
    val at: Instant,
    val reason: String,
)

/** A transfer of cash between two tills (ADR 0067 M10). */
data class CashTransfer(
    val id: UUID,
    val organisationId: UUID,
    val fromTillId: UUID,
    val toTillId: UUID,
    val amount: BigDecimal,
    val currencyCode: String,
    val requestReason: String?,
    val status: CashTransferStatus,
    val requestedBy: UUID,
    val requestedAt: Instant,
    val decision: CashTransferDecision?,
    val receipt: CashTransferReceipt?,
    val cancellation: CashTransferCancellation?,
    val rowVersion: Long,
)

/** Which transfers to list. */
data class CashTransferFilter(
    val status: CashTransferStatus? = null,
    /** The till at either end. */
    val tillId: UUID? = null,
)

/** The cash transfers between tills of a tenant. */
interface CashTransferStore {
    /** Inserts a `PENDING` transfer. */
    fun insert(
        organisationId: UUID,
        transfer: NewCashTransfer,
        actorId: UUID,
    ): CashTransfer

    /** The transfer, or null. */
    fun find(
        organisationId: UUID,
        id: UUID,
    ): CashTransfer?

    /** The transfer, locked for update, or null. */
    fun lock(
        organisationId: UUID,
        id: UUID,
    ): CashTransfer?

    /** A page, latest first, with an end in [visibleBranchIds] or of every branch when null. */
    fun list(
        organisationId: UUID,
        filter: CashTransferFilter,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): PaymentPage<CashTransfer>

    /** Decides the locked `PENDING` [transfer]. */
    fun decide(
        transfer: CashTransfer,
        to: CashTransferStatus,
        actorId: UUID,
        reason: String?,
    ): CashTransfer

    /** Records that the locked `APPROVED` [transfer] arrived and was posted. */
    fun receive(
        transfer: CashTransfer,
        journalEntryId: UUID,
        actorId: UUID,
    ): CashTransfer

    /** Calls the locked `APPROVED` [transfer] off. */
    fun cancel(
        transfer: CashTransfer,
        reason: String,
        actorId: UUID,
    ): CashTransfer
}
