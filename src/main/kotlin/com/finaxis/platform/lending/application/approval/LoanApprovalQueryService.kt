package com.finaxis.platform.lending.application.approval

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.lending.LendingBranchVisibility
import com.finaxis.platform.lending.LendingPermissionGuard
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.domain.LendingPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/**
 * Everything lending asks a second person to decide, with the [permission] that lets them, but for
 * an application for a loan: its stages are decided one by one, in the list of applications. One
 * that is [tenantWide] is decided only by who holds the permission in the whole tenant. Paying a
 * loan from the borrower's deposits or shares is not here: the module that keeps the account keeps
 * the request.
 */
enum class LoanApprovalType(
    val permission: String,
    val tenantWide: Boolean = true,
) {
    /** A part of a loan that is to be waived. */
    WAIVER(LendingPermissions.LOAN_WAIVER_APPROVE, tenantWide = false),

    /** The terms of a loan product. */
    PRODUCT_TERMS(LendingPermissions.PRODUCT_APPROVE),

    /** A rule of who approves a loan. */
    APPROVAL_POLICY(LendingPermissions.POLICY_APPROVE),

    /** An entry of the insider register. */
    INSIDER(LendingPermissions.INSIDER_APPROVE),

    /** The end of such an entry. */
    INSIDER_END(LendingPermissions.INSIDER_APPROVE),

    /** A figure of the society's core capital. */
    CORE_CAPITAL(LendingPermissions.CORE_CAPITAL_APPROVE),
}

/**
 * One record that waits for a decision, which is taken on the record's own route. [label] is the
 * loan's number, the name of the product or the policy, or the date of a capital figure, never a
 * member's name, and null for an insider; [kind] is what is waived or the insider's capacity;
 * [parentRecordId] is the loan or the product, and the record itself where it has no parent.
 */
data class PendingLoanApproval(
    val type: LoanApprovalType,
    val recordId: UUID,
    val parentRecordId: UUID,
    val label: String?,
    val kind: String?,
    val memberId: UUID?,
    val branchId: UUID?,
    val amount: BigDecimal?,
    val currencyCode: String,
    val requestedBy: UUID,
    val requestedAt: Instant,
) {
    override fun toString(): String = "PendingLoanApproval(type=$type, recordId=$recordId)"
}

/**
 * What a read of the approvals asks for: the [types] with the branches each is limited to (null is
 * every branch), whether they are the actor's [own] or everybody else's, and the one [branchId]
 * they are about, or null for them all.
 */
data class LoanApprovalFilter(
    val organisationId: UUID,
    val actorId: UUID,
    val types: Map<LoanApprovalType, Set<UUID>?>,
    val own: Boolean,
    val branchId: UUID? = null,
)

/** What a caller narrows the list to; everything they may decide when nothing is given. */
data class LoanApprovalCriteria(
    val type: LoanApprovalType? = null,
    val branchId: UUID? = null,
    val own: Boolean = false,
)

/** Reads what waits for a decision. It checks no permission: the filter says what is allowed. */
interface PendingLoanApprovalStore {
    /** A page, the oldest request first, in total order. */
    fun page(
        filter: LoanApprovalFilter,
        page: Int,
        size: Int,
    ): List<PendingLoanApproval>

    /** How many of each type there are; a type with none is absent. */
    fun counts(filter: LoanApprovalFilter): Map<LoanApprovalType, Long>
}

/**
 * What waits for a decision by the caller, of every kind [LoanApprovalType] has, in one list and
 * as counts.
 *
 * It holds the kinds the caller may decide, at the branches where they may. The caller's own
 * requests are left out unless asked for, because a second person decides them; where the tenant
 * switched that off, they are the ones the caller finds under `own`.
 */
@Service
@Transactional(readOnly = true)
class LoanApprovalQueryService(
    private val guard: LendingPermissionGuard,
    private val store: PendingLoanApprovalStore,
) {
    /**
     * A page of what waits and meets [criteria]. A type the caller may not decide is the 403
     * naming its permission, and a caller who may decide none gets the first type's. A branch
     * leaves out what is decided for the whole tenant.
     */
    @GatedRead
    fun list(
        actor: LendingActor,
        criteria: LoanApprovalCriteria,
        page: Int,
        size: Int,
    ): LendingPage<PendingLoanApproval> {
        val held = held(actor)
        val type = criteria.type
        if (type != null && type !in held) throw MissingPermissionException(type.permission)
        val asked = if (type == null) held else held.filterKeys { it == type }
        val filter = filter(actor, asked, criteria.own).copy(branchId = criteria.branchId)
        requireValidPage(page, size)
        return LendingPage(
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
        actor: LendingActor,
        own: Boolean,
    ): Map<LoanApprovalType, Long> {
        val held = held(actor)
        val counts = store.counts(filter(actor, held, own))
        return held.keys.associateWith { counts[it] ?: 0L }
    }

    private fun filter(
        actor: LendingActor,
        types: Map<LoanApprovalType, LendingBranchVisibility>,
        own: Boolean,
    ) = LoanApprovalFilter(
        organisationId = actor.organisationId,
        actorId = actor.actorId,
        types = types.mapValues { it.value.restriction },
        own = own,
    )

    /** Every type the actor may decide, and where; the refusal of the first when there is none. */
    private fun held(actor: LendingActor): Map<LoanApprovalType, LendingBranchVisibility> {
        val permissions =
            LoanApprovalType.entries
                .map { it.permission }
                .distinct()
                .associateWith { visibility(actor, it) }
        val held =
            LoanApprovalType.entries
                .mapNotNull { type ->
                    permissions[type.permission]
                        ?.takeIf { !type.tenantWide || it.restriction == null }
                        ?.let { type to it }
                }.toMap()
        if (held.isEmpty()) {
            throw MissingPermissionException(LoanApprovalType.entries.first().permission)
        }
        return held
    }

    /** Where the actor may perform the mutation, or null when nowhere. */
    private fun visibility(
        actor: LendingActor,
        permission: String,
    ): LendingBranchVisibility? =
        try {
            guard.mutationBranchVisibility(actor.actorId, actor.organisationId, permission)
        } catch (_: MissingPermissionException) {
            null
        }
}
