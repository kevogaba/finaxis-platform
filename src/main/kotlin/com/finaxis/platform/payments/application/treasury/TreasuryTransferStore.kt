package com.finaxis.platform.payments.application.treasury

import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.till.CashTransferCancellation
import com.finaxis.platform.payments.application.till.CashTransferDecision
import com.finaxis.platform.payments.application.till.CashTransferReceipt
import com.finaxis.platform.payments.domain.CashTransferStatus
import com.finaxis.platform.payments.domain.StatementDirection
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** One end of a treasury transfer. */
sealed class TreasuryEnd(
    /** The till or settlement account. */
    open val id: UUID,
) {
    /** A branch's vault. */
    data class Vault(
        override val id: UUID,
    ) : TreasuryEnd(id)

    /** A bank account or mobile-money float. */
    data class Account(
        override val id: UUID,
    ) : TreasuryEnd(id)
}

/** Money a person asks to move between a vault, a bank and a float. */
data class NewTreasuryTransfer(
    val from: TreasuryEnd,
    val to: TreasuryEnd,
    val amount: BigDecimal,
    /** The day it should have arrived. */
    val expectedOn: LocalDate,
    val reason: String?,
) {
    /** Shows the ends only. */
    override fun toString(): String = "NewTreasuryTransfer(from=$from, to=$to)"
}

/** A transfer with a bank account or float at one end or both (ADR 0067 M10). */
data class TreasuryTransfer(
    val id: UUID,
    val organisationId: UUID,
    val from: TreasuryEnd,
    val to: TreasuryEnd,
    val amount: BigDecimal,
    val currencyCode: String,
    val expectedOn: LocalDate,
    val requestReason: String?,
    val status: CashTransferStatus,
    val requestedBy: UUID,
    val requestedAt: Instant,
    val decision: CashTransferDecision?,
    /** What the statement will show, as the sender stated it. */
    val externalReference: String?,
    /** The journal that put it in transit; null until it was sent. */
    val sentJournalId: UUID?,
    val receipt: CashTransferReceipt?,
    val cancellation: CashTransferCancellation?,
    val rowVersion: Long,
) {
    /** Shows the id and status only. */
    override fun toString(): String = "TreasuryTransfer(id=$id, status=$status)"
}

/** Which transfers a list shows; a null shows all. */
data class TreasuryTransferFilter(
    val status: CashTransferStatus? = null,
    /** Only those expected before this day. */
    val expectedBefore: LocalDate? = null,
)

/** A statement line that may show the arrival of a transfer. */
data class ArrivalLine(
    val id: UUID,
    val settlementAccountId: UUID,
    val direction: StatementDirection,
    val amount: BigDecimal,
    /** Whether nothing explains it yet. */
    val unmatched: Boolean,
)

/** The transfers with a bank or float end of a tenant, kept in `cash_transfer` (`V114`). */
@Suppress("TooManyFunctions") // One method per write and query of the port.
interface TreasuryTransferStore {
    /** Inserts a `PENDING` transfer. */
    fun insert(
        organisationId: UUID,
        transfer: NewTreasuryTransfer,
        actorId: UUID,
    ): TreasuryTransfer

    /** The transfer, locked for update when [forUpdate], or null. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): TreasuryTransfer?

    /** The transfer, when an end is in [visibleBranchIds] or that is null. */
    fun findVisible(
        organisationId: UUID,
        id: UUID,
        visibleBranchIds: Set<UUID>?,
    ): TreasuryTransfer?

    /** A page, latest first, with an end in [visibleBranchIds] or of every branch when null. */
    fun list(
        organisationId: UUID,
        filter: TreasuryTransferFilter,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): PaymentPage<TreasuryTransfer>

    /** Whether a transfer from or to [end] waits, may be sent or is on its way. */
    fun hasOpen(
        organisationId: UUID,
        end: TreasuryEnd,
    ): Boolean

    /** Decides the locked `PENDING` [transfer]. */
    fun decide(
        transfer: TreasuryTransfer,
        to: CashTransferStatus,
        actorId: UUID,
        reason: String?,
    ): TreasuryTransfer

    /** Records that the locked `APPROVED` [transfer] left. */
    fun send(
        transfer: TreasuryTransfer,
        journalId: UUID,
        reference: String?,
        actorId: UUID,
    ): TreasuryTransfer

    /** Records that the locked `SENT` [transfer] arrived. */
    fun receive(
        transfer: TreasuryTransfer,
        journalId: UUID,
        actorId: UUID,
    ): TreasuryTransfer

    /** Calls the locked `APPROVED` or `SENT` [transfer] off. */
    fun cancel(
        transfer: TreasuryTransfer,
        reason: String,
        actorId: UUID,
    ): TreasuryTransfer

    /** A statement line, locked for update, or null. */
    fun lockLine(
        organisationId: UUID,
        lineId: UUID,
    ): ArrivalLine?

    /** Records that the locked, unmatched [lineId] is the arrival of [transfer]. */
    fun matchLine(
        transfer: TreasuryTransfer,
        lineId: UUID,
    )
}
