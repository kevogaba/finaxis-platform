package com.finaxis.platform.deposits.application.approval

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.deposits.DepositBranchVisibility
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.domain.DepositPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/**
 * Everything deposits asks a second person to decide, with the [permission] that lets them. One
 * that is [tenantWide] is decided only by who holds the permission in the whole tenant. Paying a
 * loan from an account is not here: the module that lends decides it with the loan.
 */
enum class DepositApprovalType(
    val permission: String,
    val tenantWide: Boolean = false,
) {
    /** An act on a BOSA account: freezing, releasing, or a legal hold. */
    BOSA_ACCOUNT_REQUEST(DepositPermissions.BOSA_DEPOSIT_APPROVE),

    /** An act on a savings account: those of a BOSA one, reactivating, or ending a term. */
    SAVINGS_ACCOUNT_REQUEST(DepositPermissions.SAVINGS_APPROVE),

    /** Unclaimed savings that are to leave the account for good. */
    UNCLAIMED_SAVINGS(DepositPermissions.UNCLAIMED_ASSET_APPROVE),

    /** The interest a year of BOSA deposits earns, or the rate of members who leave. */
    BOSA_INTEREST(DepositPermissions.BOSA_INTEREST_APPROVE, tenantWide = true),

    /** The terms of a BOSA product. */
    BOSA_PRODUCT_TERMS(DepositPermissions.BOSA_PRODUCT_APPROVE, tenantWide = true),

    /** The terms of a savings product. */
    SAVINGS_PRODUCT_TERMS(DepositPermissions.SAVINGS_PRODUCT_APPROVE, tenantWide = true),
}

/**
 * One record that waits for a decision, which is taken on the record's own route. [label] is the
 * account's number or the product's name, never a member's; [kind] is what an account request asks
 * or whether interest is of a year, and null for every other type; [parentRecordId] is the account
 * or the product.
 */
data class PendingDepositApproval(
    val type: DepositApprovalType,
    val recordId: UUID,
    val parentRecordId: UUID,
    val label: String,
    val kind: String?,
    val memberId: UUID?,
    val branchId: UUID?,
    val amount: BigDecimal?,
    val currencyCode: String,
    val requestedBy: UUID,
    val requestedAt: Instant,
) {
    override fun toString(): String = "PendingDepositApproval(type=$type, recordId=$recordId)"
}

/**
 * What a read of the approvals asks for: the [types] with the branches each is limited to (null is
 * every branch), whether they are the actor's [own] or everybody else's, and the one [branchId]
 * they are about, or null for them all.
 */
data class DepositApprovalFilter(
    val organisationId: UUID,
    val actorId: UUID,
    val types: Map<DepositApprovalType, Set<UUID>?>,
    val own: Boolean,
    val branchId: UUID? = null,
)

/** What a caller narrows the list to; everything they may decide when nothing is given. */
data class DepositApprovalCriteria(
    val type: DepositApprovalType? = null,
    val branchId: UUID? = null,
    val own: Boolean = false,
)

/** Reads what waits for a decision. It checks no permission: the filter says what is allowed. */
interface PendingDepositApprovalStore {
    /** A page, the oldest request first, in total order. */
    fun page(
        filter: DepositApprovalFilter,
        page: Int,
        size: Int,
    ): List<PendingDepositApproval>

    /** How many of each type there are; a type with none is absent. */
    fun counts(filter: DepositApprovalFilter): Map<DepositApprovalType, Long>
}

/**
 * What waits for a decision by the caller, of every kind deposits has, in one list and as counts.
 *
 * It holds the kinds the caller may decide, at the branches where they may. The caller's own
 * requests are left out unless asked for, because a second person decides them; where the tenant
 * switched that off, they are the ones the caller finds under `own`.
 */
@Service
@Transactional(readOnly = true)
class DepositApprovalQueryService(
    private val guard: DepositPermissionGuard,
    private val store: PendingDepositApprovalStore,
) {
    /**
     * A page of what waits and meets [criteria]. A type the caller may not decide is the 403
     * naming its permission, and a caller who may decide none gets the first type's. A branch
     * leaves out what is decided for the whole tenant.
     */
    @GatedRead
    fun list(
        actor: DepositActor,
        criteria: DepositApprovalCriteria,
        page: Int,
        size: Int,
    ): DepositPage<PendingDepositApproval> {
        val held = held(actor)
        val type = criteria.type
        if (type != null && type !in held) throw MissingPermissionException(type.permission)
        val asked = if (type == null) held else held.filterKeys { it == type }
        val filter = filter(actor, asked, criteria.own).copy(branchId = criteria.branchId)
        requireValidPage(page, size)
        return DepositPage(
            items = store.page(filter, page, size),
            totalItems = store.counts(filter).values.sum(),
        )
    }

    /**
     * How many of each type wait: one the caller may decide is there even at zero, and one they
     * may not is absent. Refused like [list].
     */
    @GatedRead
    fun counts(
        actor: DepositActor,
        own: Boolean,
    ): Map<DepositApprovalType, Long> {
        val held = held(actor)
        val counts = store.counts(filter(actor, held, own))
        return held.keys.associateWith { counts[it] ?: 0L }
    }

    private fun filter(
        actor: DepositActor,
        types: Map<DepositApprovalType, DepositBranchVisibility>,
        own: Boolean,
    ) = DepositApprovalFilter(
        organisationId = actor.organisationId,
        actorId = actor.actorId,
        types = types.mapValues { it.value.restriction },
        own = own,
    )

    /** Every type the actor may decide, and where; the refusal of the first when there is none. */
    private fun held(actor: DepositActor): Map<DepositApprovalType, DepositBranchVisibility> {
        val permissions =
            DepositApprovalType.entries
                .map { it.permission }
                .distinct()
                .associateWith { visibility(actor, it) }
        val held =
            DepositApprovalType.entries
                .mapNotNull { type ->
                    permissions[type.permission]
                        ?.takeIf { !type.tenantWide || it.restriction == null }
                        ?.let { type to it }
                }.toMap()
        if (held.isEmpty()) {
            throw MissingPermissionException(DepositApprovalType.entries.first().permission)
        }
        return held
    }

    /** Where the actor may perform the mutation, or null when nowhere. */
    private fun visibility(
        actor: DepositActor,
        permission: String,
    ): DepositBranchVisibility? =
        try {
            guard.mutationBranchVisibility(actor.actorId, actor.organisationId, permission)
        } catch (_: MissingPermissionException) {
            null
        }
}
