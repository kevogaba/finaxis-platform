package com.finaxis.platform.payments.application.teller

import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.till.TillSession
import com.finaxis.platform.payments.domain.TellerApprovalStatus
import com.finaxis.platform.payments.domain.TellerOperation
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** What a teller does with cash: whose it is, how much, and the payout it pays, if one. */
data class TellerAct(
    val operation: TellerOperation,
    val memberId: UUID,
    /** Set exactly for a `PAYOUT`. */
    val payoutId: UUID?,
    val amount: BigDecimal,
    val currencyCode: String,
    /** Whether a teller with no limit of their own may not do it alone; not stored. */
    val limitRequired: Boolean = false,
) {
    override fun toString(): String = "TellerAct(operation=$operation, memberId=$memberId)"
}

/** A request to do [act] above the teller's own limit, and its decision (`V120`). */
data class TellerApproval(
    val id: UUID,
    val organisationId: UUID,
    val tillSessionId: UUID,
    val act: TellerAct,
    val receiptId: UUID?,
    val status: TellerApprovalStatus,
    val requestedBy: UUID,
    val requestedAt: Instant,
    val decidedBy: UUID?,
    val decidedAt: Instant?,
    val decisionReason: String?,
    val selfApproved: Boolean,
    val rowVersion: Long,
) {
    override fun toString(): String = "TellerApproval(id=$id, status=$status)"
}

/** Stores the approvals of cash above a teller's limit. */
interface TellerApprovalStore {
    /**
     * Inserts a `PENDING` request at [session].
     *
     * @throws org.springframework.dao.DuplicateKeyException when one for the payout is not over
     */
    fun insert(
        session: TillSession,
        act: TellerAct,
        actorId: UUID,
    ): TellerApproval

    /** One approval, held `FOR UPDATE` when [forUpdate]. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): TellerApproval?

    /** A page of approvals at tills of [visibleBranchIds] (null: all), latest first. */
    fun list(
        organisationId: UUID,
        status: TellerApprovalStatus?,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): PaymentPage<TellerApproval>

    /** Decides the locked, pending [approval]; [reason] exactly when it is rejected. */
    fun decide(
        approval: TellerApproval,
        to: TellerApprovalStatus,
        reason: String?,
        actorId: UUID,
    ): TellerApproval

    /** Records that the locked, approved [approval] was used, for [receiptId] when it is one. */
    fun use(
        approval: TellerApproval,
        receiptId: UUID?,
        actorId: UUID,
    ): TellerApproval

    /** Ends whatever still waits or is good at the locked [session]. */
    fun expire(
        session: TillSession,
        actorId: UUID,
    )
}
