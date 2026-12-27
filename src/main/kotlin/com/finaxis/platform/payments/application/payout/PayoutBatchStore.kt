package com.finaxis.platform.payments.application.payout

import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.settlement.SettlementAccount
import com.finaxis.platform.payments.domain.PayoutBatchStatus
import com.finaxis.platform.payments.domain.PayoutFileLine
import com.finaxis.platform.payments.domain.PayoutStatus
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** The file of a batch, once made. */
data class PayoutBatchFile(
    val storedObjectId: UUID,
    val at: Instant,
)

/** A stored batch (`V116`). [toString] shows no amount. */
data class PayoutBatch(
    val id: UUID,
    val organisationId: UUID,
    val settlementAccountId: UUID,
    val fileProfileId: UUID,
    val payoutCount: Int,
    val totalAmount: BigDecimal,
    /** The currency of the settlement account, which never changes. */
    val currencyCode: String,
    val status: PayoutBatchStatus,
    val proposedBy: UUID,
    val proposedAt: Instant,
    val decision: PayoutDecision?,
    val file: PayoutBatchFile?,
    val rowVersion: Long,
) {
    override fun toString(): String = "PayoutBatch(id=$id, status=$status)"
}

/** Stores the payout batches of a tenant and what binds payouts to them. */
@Suppress("TooManyFunctions") // One method per query of the port.
interface PayoutBatchStore {
    /**
     * Locks the payouts, oldest first, that a file of [channel] could pay: they wait, are in no
     * batch, and their member has an approved account. Only those of [payoutIds] when given.
     */
    fun lockPayable(
        organisationId: UUID,
        channel: PayoutChannel,
        payoutIds: Set<UUID>?,
        limit: Int,
    ): List<Payout>

    /** Inserts a `PENDING` batch of the locked [payouts], out of [account]. */
    fun insert(
        account: SettlementAccount,
        fileProfileId: UUID,
        payouts: List<Payout>,
        actorId: UUID,
    ): PayoutBatch

    /** One batch of the tenant, held `FOR UPDATE` when [forUpdate]. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): PayoutBatch?

    /** A page of the tenant's batches, latest first, of one [status] when given. */
    fun list(
        organisationId: UUID,
        status: PayoutBatchStatus?,
        page: Int,
        size: Int,
    ): PaymentPage<PayoutBatch>

    /**
     * Copies to each payout of the locked batch the details its member is paid on now, and returns
     * what its file would hold. Null when a member no longer has an approved account.
     */
    fun approvePayouts(
        batch: PayoutBatch,
        actorId: UUID,
    ): List<PayoutFileLine>?

    /** Lets the payouts of the locked batch wait again, in no batch. */
    fun releasePayouts(
        batch: PayoutBatch,
        actorId: UUID,
    )

    /** Decides the locked, pending batch. */
    fun decide(
        batch: PayoutBatch,
        to: PayoutBatchStatus,
        actorId: UUID,
        reason: String?,
    ): PayoutBatch

    /** The payouts of the batch in [status], oldest first, at most [limit]. */
    fun payoutIds(
        batch: PayoutBatch,
        status: PayoutStatus,
        limit: Int = Int.MAX_VALUE,
    ): List<UUID>

    /** What the file of the batch holds: its issued payouts, in a stable order. */
    fun fileLines(batch: PayoutBatch): List<PayoutFileLine>

    /** Records the file of the locked, approved batch. */
    fun markExported(
        batch: PayoutBatch,
        storedObjectId: UUID,
        actorId: UUID,
    ): PayoutBatch

    /** Marks the locked batch settled, whose every payout is confirmed or failed. */
    fun markSettled(
        batch: PayoutBatch,
        actorId: UUID,
    ): PayoutBatch
}

/** Settles the locked [batch] once none of its payouts is still under way. */
internal fun PayoutBatchStore.settleIfOver(
    batch: PayoutBatch,
    actorId: UUID,
) {
    val open =
        listOf(PayoutStatus.APPROVED, PayoutStatus.ISSUED)
            .any { payoutIds(batch, it, limit = 1).isNotEmpty() }
    if (!open) markSettled(batch, actorId)
}
