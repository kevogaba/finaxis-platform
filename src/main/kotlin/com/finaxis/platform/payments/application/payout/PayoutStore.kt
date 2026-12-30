package com.finaxis.platform.payments.application.payout

import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.common.payments.PayoutRequest
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.domain.PayoutFailureCode
import com.finaxis.platform.payments.domain.PayoutStatus
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** What a payout is for, as its product named it. */
data class PayoutOrigin(
    val module: String,
    val reference: String,
    /** The journal that credited the payouts clearing account. */
    val journalId: UUID,
)

/** How a payout left the society. */
data class PayoutIssue(
    val journalId: UUID,
    val settlementAccountId: UUID?,
    val tillSessionId: UUID?,
)

/** The nominee of a member who died, whom a payout is for. */
data class PayoutNominee(
    val relatedPartyId: UUID,
    /** Only a read fills it, so that no answer of a change keeps a name. */
    val fullName: String? = null,
) {
    override fun toString(): String = "PayoutNominee(relatedPartyId=$relatedPartyId)"
}

/** A stored payout (`V116`). [toString] shows no amount. */
data class Payout(
    val id: UUID,
    val organisationId: UUID,
    val number: String,
    val source: PayoutOrigin,
    val memberId: UUID,
    /** Who gets it in place of the member, or null. */
    val nominee: PayoutNominee?,
    val branchId: UUID,
    val amount: BigDecimal,
    val currencyCode: String,
    val channel: PayoutChannel,
    /** Whether a teller pays it in cash without its own approval ([PayoutRequest]). */
    val tellerDecides: Boolean,
    val memberPayoutAccountId: UUID?,
    val batchId: UUID?,
    val issue: PayoutIssue?,
    val externalReference: String?,
    val failureCode: PayoutFailureCode?,
    val status: PayoutStatus,
    val requestedBy: UUID,
    val requestedAt: Instant,
    /** Who approved it with its batch, or called it off. */
    val decidedBy: UUID?,
    val decidedAt: Instant?,
    val decisionReason: String?,
    val rowVersion: Long,
) {
    override fun toString(): String = "Payout(id=$id, number=$number, status=$status)"
}

/** Which payouts a list shows; a null shows all. */
data class PayoutFilter(
    val status: PayoutStatus? = null,
    val channel: PayoutChannel? = null,
    val memberId: UUID? = null,
    val batchId: UUID? = null,
    val branchId: UUID? = null,
    /** A whole payout number, so at most one payout. */
    val number: String? = null,
)

/** Stores the payouts of a tenant. */
@Suppress("TooManyFunctions") // One method per query of the port.
interface PayoutStore {
    /**
     * Inserts a `PENDING` payout under the tenant's next number, which a rollback gives back.
     *
     * @throws org.springframework.dao.DuplicateKeyException when its source asked for it already
     */
    fun insert(
        request: PayoutRequest,
        channel: PayoutChannel,
    ): Payout

    /** The payout [reference] of [module] names, or null. */
    fun findBySource(
        organisationId: UUID,
        module: String,
        reference: String,
    ): Payout?

    /** One payout, held `FOR UPDATE` when [forUpdate]. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): Payout?

    /** A page of payouts in [visibleBranchIds] (null: all), latest first. */
    fun list(
        organisationId: UUID,
        filter: PayoutFilter,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): PaymentPage<Payout>

    /** Changes how the locked, pending payout is paid. */
    fun chooseChannel(
        payout: Payout,
        channel: PayoutChannel,
        actorId: UUID,
    ): Payout

    /** Approves the locked, pending payout on its own, without a batch. */
    fun markApproved(
        payout: Payout,
        actorId: UUID,
    ): Payout

    /** Calls the locked payout, of which nothing was posted, off. */
    fun cancel(
        payout: Payout,
        reason: String,
        actorId: UUID,
    ): Payout

    /** Records that the locked, approved payout was posted. */
    fun markIssued(
        payout: Payout,
        issue: PayoutIssue,
        actorId: UUID,
    ): Payout

    /** Records that the locked, issued payout reached the member. */
    fun markConfirmed(
        payout: Payout,
        externalReference: String?,
        actorId: UUID,
    ): Payout

    /** Records that the locked, issued payout did not reach the member. */
    fun markFailed(
        payout: Payout,
        failureCode: PayoutFailureCode,
        actorId: UUID,
    ): Payout

    /** Whether the member has a payout that is not over. */
    fun isOpenFor(
        organisationId: UUID,
        memberId: UUID,
    ): Boolean
}
