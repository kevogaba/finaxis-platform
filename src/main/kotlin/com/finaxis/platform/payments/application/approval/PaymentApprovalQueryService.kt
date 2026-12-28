package com.finaxis.platform.payments.application.approval

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.payments.PaymentBranchVisibility
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.domain.PaymentPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/**
 * Everything payments asks a second person to decide, with the [permission] that lets them. One
 * that is [tenantWide] is decided only by who holds the permission in the whole tenant.
 */
enum class PaymentApprovalType(
    val permission: String,
    val tenantWide: Boolean = false,
) {
    /** Cash above a teller's own limit. A member may be standing at the counter. */
    TELLER_APPROVAL(PaymentPermissions.TELLER_APPROVE),

    /** What a till was counted over or short. */
    TILL_VARIANCE(PaymentPermissions.SESSION_SUPERVISE),

    /** Cash from one till to another. */
    CASH_TRANSFER(PaymentPermissions.TRANSFER_APPROVE),

    /** Money to or from a bank account or a float. */
    TREASURY_TRANSFER(PaymentPermissions.TRANSFER_APPROVE),

    /** A receipt to undo. */
    RECEIPT_REVERSAL(PaymentPermissions.RECEIPT_REVERSAL_APPROVE),

    /** Whose unidentified money it is said to be. */
    SUSPENSE_RESOLUTION(PaymentPermissions.SUSPENSE_APPROVE),

    /** A payout in cash or by cheque, which is approved alone. */
    PAYOUT(PaymentPermissions.PAYOUT_APPROVE),

    /** A batch of payouts to bank and mobile-money accounts. */
    PAYOUT_BATCH(PaymentPermissions.PAYOUT_APPROVE, tenantWide = true),

    /** Who stays unpaid when an employer paid less than its file says. */
    CHECKOFF_REMITTANCE(PaymentPermissions.CHECKOFF_APPROVE, tenantWide = true),

    /** Where a member is paid, decided at the member's home branch. */
    MEMBER_PAYOUT_ACCOUNT(PaymentPermissions.PAYOUT_ACCOUNT_APPROVE),

    /** A bank or mobile-money account of the society. */
    SETTLEMENT_ACCOUNT(PaymentPermissions.SETTLEMENT_APPROVE, tenantWide = true),
}

/**
 * One record that waits for a decision, which is taken on the record's own route. [label] is a
 * name, a code or a number of the society's own, never a member's; [parentRecordId] is the record
 * whose route holds this one: a difference's till, a reversal's receipt, a resolution's item, a
 * remittance's cycle, and null for every other type.
 */
data class PendingPaymentApproval(
    val type: PaymentApprovalType,
    val recordId: UUID,
    val parentRecordId: UUID?,
    val label: String?,
    val memberId: UUID?,
    val employerId: UUID?,
    val branchId: UUID?,
    val amount: BigDecimal?,
    val currencyCode: String?,
    val requestedBy: UUID?,
    val requestedAt: Instant,
)

/**
 * What a read of the approvals asks for: the [types] with the branches each is limited to (null is
 * every branch), whether they are the actor's [own] or everybody else's, and the one [branchId]
 * they are about, or null for them all.
 */
data class PaymentApprovalFilter(
    val organisationId: UUID,
    val actorId: UUID,
    val types: Map<PaymentApprovalType, Set<UUID>?>,
    val own: Boolean,
    val branchId: UUID? = null,
)

/** What a caller narrows the list to; everything they may decide when nothing is given. */
data class PaymentApprovalCriteria(
    val type: PaymentApprovalType? = null,
    val branchId: UUID? = null,
    val own: Boolean = false,
)

/** Reads what waits for a decision. It checks no permission: the filter says what is allowed. */
interface PendingPaymentApprovalStore {
    /** A page, what holds up a teller first and then the oldest request first, in total order. */
    fun page(
        filter: PaymentApprovalFilter,
        page: Int,
        size: Int,
    ): List<PendingPaymentApproval>

    /** How many of each type there are; a type with none is absent. */
    fun counts(filter: PaymentApprovalFilter): Map<PaymentApprovalType, Long>
}

/**
 * What waits for a decision by the caller, of every kind payments has, in one list and as counts.
 *
 * It holds the kinds the caller may decide, at the branches where they may. It is an upper bound:
 * an amount limit, or having had a part in the money, may still refuse the decision itself. The
 * caller's own requests are left out unless asked for, because a second person decides them; where
 * the tenant switched that off, they are the ones the caller finds under `own`.
 */
@Service
@Transactional(readOnly = true)
class PaymentApprovalQueryService(
    private val guard: PaymentPermissionGuard,
    private val store: PendingPaymentApprovalStore,
) {
    /**
     * A page of what waits and meets [criteria]. A type the caller may not decide is the 403
     * naming its permission, and a caller who may decide none gets the first type's. A branch
     * leaves out what is decided for the whole tenant.
     */
    @GatedRead
    fun list(
        actor: PaymentActor,
        criteria: PaymentApprovalCriteria,
        page: Int,
        size: Int,
    ): PaymentPage<PendingPaymentApproval> {
        val held = held(actor)
        val type = criteria.type
        if (type != null && type !in held) throw MissingPermissionException(type.permission)
        val asked = if (type == null) held else held.filterKeys { it == type }
        val filter = filter(actor, asked, criteria.own).copy(branchId = criteria.branchId)
        requireValidPage(page, size)
        return PaymentPage(store.page(filter, page, size), store.counts(filter).values.sum())
    }

    /**
     * How many of each type wait: one the caller may decide is there even at zero, and one they
     * may not is absent. Refused like [list].
     */
    @GatedRead
    fun counts(
        actor: PaymentActor,
        own: Boolean,
    ): Map<PaymentApprovalType, Long> {
        val held = held(actor)
        val counts = store.counts(filter(actor, held, own))
        return held.keys.associateWith { counts[it] ?: 0L }
    }

    private fun filter(
        actor: PaymentActor,
        types: Map<PaymentApprovalType, PaymentBranchVisibility>,
        own: Boolean,
    ) = PaymentApprovalFilter(
        organisationId = actor.organisationId,
        actorId = actor.actorId,
        types = types.mapValues { it.value.restriction },
        own = own,
    )

    /** Every type the actor may decide, and where; the refusal of the first when there is none. */
    private fun held(actor: PaymentActor): Map<PaymentApprovalType, PaymentBranchVisibility> {
        val permissions =
            PaymentApprovalType.entries
                .map { it.permission }
                .distinct()
                .associateWith { visibility(actor, it) }
        val held =
            PaymentApprovalType.entries
                .mapNotNull { type ->
                    permissions[type.permission]
                        ?.takeIf { !type.tenantWide || it.restriction == null }
                        ?.let { type to it }
                }.toMap()
        if (held.isEmpty()) {
            throw MissingPermissionException(PaymentApprovalType.entries.first().permission)
        }
        return held
    }

    /** Where the actor may perform the mutation, or null when nowhere. */
    private fun visibility(
        actor: PaymentActor,
        permission: String,
    ): PaymentBranchVisibility? =
        try {
            guard.mutationBranchVisibility(actor.actorId, actor.organisationId, permission)
        } catch (_: MissingPermissionException) {
            null
        }
}
