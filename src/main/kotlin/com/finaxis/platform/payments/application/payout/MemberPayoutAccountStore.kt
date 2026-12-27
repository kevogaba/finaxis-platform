package com.finaxis.platform.payments.application.payout

import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.domain.MemberPayoutAccountStatus
import com.finaxis.platform.payments.domain.PayoutBeneficiary
import java.time.Instant
import java.util.UUID

/** Who decided on a proposal of this package, when and why. */
data class PayoutDecision(
    val by: UUID,
    val at: Instant,
    val reason: String?,
    val selfApproved: Boolean,
)

/** An account to pay a member on, as it is proposed. */
data class NewMemberPayoutAccount(
    val memberId: UUID,
    val channel: PayoutChannel,
    val beneficiary: PayoutBeneficiary,
    /** Whether a payout with no channel of its own goes there. */
    val preferred: Boolean,
)

/** A stored payout account (`V116`); its details are read apart, by who may decide on it. */
data class MemberPayoutAccount(
    val id: UUID,
    val organisationId: UUID,
    val memberId: UUID,
    val channel: PayoutChannel,
    val accountMasked: String,
    val preferred: Boolean,
    val status: MemberPayoutAccountStatus,
    val proposedBy: UUID,
    val proposedAt: Instant,
    val decision: PayoutDecision?,
    val endedAt: Instant?,
    val rowVersion: Long,
)

/** Stores where the members of a tenant are paid. */
@Suppress("TooManyFunctions") // One method per query of the port.
interface MemberPayoutAccountStore {
    /**
     * Inserts a `PENDING` account, its details sealed.
     *
     * @throws org.springframework.dao.DuplicateKeyException when the member has a pending one of
     *   the channel
     */
    fun insert(
        organisationId: UUID,
        account: NewMemberPayoutAccount,
        actorId: UUID,
    ): MemberPayoutAccount

    /**
     * One account of [memberId]. With [forUpdate] every proposed or approved account of the member
     * is held, because approving one changes the others.
     */
    fun find(
        organisationId: UUID,
        memberId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): MemberPayoutAccount?

    /** The details of [account], opened; null once erased. */
    fun beneficiaryOf(account: MemberPayoutAccount): PayoutBeneficiary?

    /** A page of the tenant's accounts of one [memberId] and [status] when given, newest first. */
    fun list(
        organisationId: UUID,
        memberId: UUID?,
        status: MemberPayoutAccountStatus?,
        page: Int,
        size: Int,
    ): PaymentPage<MemberPayoutAccount>

    /** The channel of the member's preferred approved account, or null. */
    fun preferredChannel(
        organisationId: UUID,
        memberId: UUID,
    ): PayoutChannel?

    /**
     * Approves the locked, pending account. It ends the one it replaces, and takes over the
     * preference from the member's other account when it is preferred.
     */
    fun approve(
        account: MemberPayoutAccount,
        actorId: UUID,
    ): MemberPayoutAccount

    /** Ends the wait of the locked, pending account with `REJECTED` or `WITHDRAWN`. */
    fun close(
        account: MemberPayoutAccount,
        to: MemberPayoutAccountStatus,
        actorId: UUID,
        reason: String?,
    ): MemberPayoutAccount

    /** Ends the locked, approved account. */
    fun end(
        account: MemberPayoutAccount,
        actorId: UUID,
    ): MemberPayoutAccount

    /** Whether a proposal waits for the member. */
    fun isWaiting(
        organisationId: UUID,
        memberId: UUID,
    ): Boolean
}
