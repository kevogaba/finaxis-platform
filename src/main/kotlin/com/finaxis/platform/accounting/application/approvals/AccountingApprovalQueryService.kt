package com.finaxis.platform.accounting.application.approvals

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.HistoryPage
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.common.application.ActorRef
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

/** Everything accounting asks a second person to approve, with the [permission] that lets them. */
enum class AccountingApprovalType(
    val permission: String,
) {
    /** A GL account. */
    GL_ACCOUNT(AccountingPermissions.GL_ACCOUNT_APPROVE),

    /** A manual journal. */
    MANUAL_JOURNAL(AccountingPermissions.JOURNAL_APPROVE),

    /** A request to close a fiscal period. */
    FISCAL_PERIOD_CLOSE(AccountingPermissions.FISCAL_PERIOD_CLOSE),

    /** A version of a posting rule. */
    POSTING_RULE_VERSION(AccountingPermissions.POSTING_RULE_APPROVE),

    /** A reference exchange rate. */
    EXCHANGE_RATE(AccountingPermissions.EXCHANGE_RATE_APPROVE),

    /** An exchange-rate tolerance. */
    EXCHANGE_RATE_TOLERANCE(AccountingPermissions.EXCHANGE_RATE_TOLERANCE_APPROVE),

    /** An account-role mapping set. */
    ACCOUNT_MAPPING_SET(AccountingPermissions.ACCOUNT_MAPPING_APPROVE),

    /** An opening-balance batch. */
    OPENING_BALANCE(AccountingPermissions.OPENING_BALANCE_APPROVE),

    /** The adoption of a chart template. */
    CHART_TEMPLATE_ADOPTION(AccountingPermissions.CHART_TEMPLATE_APPROVE),

    /** An appropriation of a year's surplus. */
    SURPLUS_APPROPRIATION(AccountingPermissions.APPROPRIATION_APPROVE),

    /** A balance-watch threshold. */
    BALANCE_WATCH_THRESHOLD(AccountingPermissions.BALANCE_WATCH_THRESHOLD_APPROVE),
}

/**
 * One record awaiting a decision. [label] says what it is in a few words and is never built from an
 * amount; [submittedBy] is null when the submitter is not a member of the tenant. [parentRecordId]
 * is the record whose page shows this one: the fiscal period of a close request, the rule of a
 * posting rule version, and null for every other type.
 */
data class PendingAccountingApproval(
    val type: AccountingApprovalType,
    val recordId: UUID,
    val parentRecordId: UUID?,
    val label: String,
    val submittedBy: ActorRef?,
    val submittedAt: Instant,
    val branchId: UUID?,
)

/**
 * Reads what awaits a decision. Both reads answer for the same records: pending, of one of the
 * types asked for, in the tenant, and neither made nor last submitted by the actor. It checks no
 * permission: the types are those the caller was found to hold.
 */
interface PendingAccountingApprovalStore {
    /** At most [limit] of them from [offset], oldest submission first, in a total order. */
    fun page(
        organisationId: UUID,
        actorId: UUID,
        types: Set<AccountingApprovalType>,
        offset: Long,
        limit: Int,
    ): List<PendingAccountingApproval>

    /** How many of each type there are; a type with none is absent. */
    fun counts(
        organisationId: UUID,
        actorId: UUID,
        types: Set<AccountingApprovalType>,
    ): Map<AccountingApprovalType, Long>
}

/**
 * What awaits an accounting approval by the caller, in one list and as counts (ADR 0038, amended).
 *
 * It holds the types the caller may approve and leaves out the caller's own work, which the
 * maker-checker rule would refuse. It is an upper bound: an approval limit, a journal of another
 * branch or having approved the tolerance being replaced may still refuse the approval itself,
 * which stays on each record's own route.
 */
@Service
class AccountingApprovalQueryService(
    private val store: PendingAccountingApprovalStore,
    private val permissions: AccountingPermissionGuard,
    private val pagination: PaginationProperties,
) {
    /**
     * One page of the approvals waiting for the caller, oldest submission first, optionally of one
     * [type]. A [type] the caller may not approve is the 403 naming its permission, and a caller
     * who may approve none gets the first type's.
     */
    @Transactional(readOnly = true)
    @GatedRead
    fun list(
        organisationId: UUID,
        actorId: UUID,
        type: AccountingApprovalType?,
        page: Int,
        pageSize: Int?,
    ): HistoryPage<PendingAccountingApproval> {
        val types =
            type?.let { require(organisationId, actorId, it) } ?: held(organisationId, actorId)
        val size = HistoryPage.requireBounded(page, pageSize, pagination)
        return HistoryPage(
            items = store.page(organisationId, actorId, types, page.toLong() * size, size),
            page = page,
            pageSize = size,
            totalItems = store.counts(organisationId, actorId, types).values.sum(),
        )
    }

    /**
     * How many approvals of each type wait for the caller: a type the caller may approve is there
     * even at zero, and one the caller may not approve is absent. Refused like [list].
     */
    @Transactional(readOnly = true)
    @GatedRead
    fun pendingCounts(
        organisationId: UUID,
        actorId: UUID,
    ): Map<AccountingApprovalType, Long> {
        val types = held(organisationId, actorId)
        val counts = store.counts(organisationId, actorId, types)
        return types.associateWith { counts[it] ?: 0L }
    }

    /** Every type the actor may approve; the refusal of the first type when there is none. */
    private fun held(
        organisationId: UUID,
        actorId: UUID,
    ): Set<AccountingApprovalType> {
        val codes =
            permissions.heldTenantPermissions(
                actorId,
                organisationId,
                AccountingApprovalType.entries.map { it.permission }.toSet(),
            )
        if (codes.isEmpty()) {
            require(organisationId, actorId, AccountingApprovalType.entries.first())
        }
        return AccountingApprovalType.entries.filter { it.permission in codes }.toSet()
    }

    private fun require(
        organisationId: UUID,
        actorId: UUID,
        type: AccountingApprovalType,
    ): Set<AccountingApprovalType> {
        permissions.requireTenantPermission(actorId, organisationId, type.permission)
        return setOf(type)
    }
}
