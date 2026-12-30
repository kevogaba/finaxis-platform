package com.finaxis.platform.deposits.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.account.ContributionArrears
import com.finaxis.platform.deposits.application.account.DepositDues
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.member.AdmittedMembers
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Which members to look at, and how many of those behind to answer. */
data class ContributionArrearsQuery(
    val branchId: UUID?,
    val after: UUID?,
    val size: Int,
)

/**
 * Members behind with their monthly deposits. [next] is where the following page starts, null on
 * the last; a page may hold fewer than were asked for, or none, and still have a next one.
 */
data class ContributionArrearsPage(
    val items: List<ContributionArrears>,
    val currencyCode: String,
    val next: UUID?,
)

/**
 * The gated listing of members behind with their monthly deposits (#598, ADR 0068 N4), by the view
 * of those deposits tenant-wide or at the member's home branch, which is their only gate.
 */
@Service
class ContributionArrearsQueryService(
    private val guard: DepositPermissionGuard,
    private val members: AdmittedMembers,
    private val dues: DepositDues,
    private val tenants: DepositTenantLookup,
) {
    /**
     * One page by member id. Being behind is worked out, not stored, so it reads on through the
     * register until the page is full, and stops after [MOST_SCANNED] members to stay bounded.
     */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun overdue(
        actor: DepositActor,
        policy: FamilyPolicy,
        query: ContributionArrearsQuery,
    ): ContributionArrearsPage {
        val branches = readableBranches(actor, policy, query.branchId)
        requireValidPage(page = 0, size = query.size)
        val organisation = actor.organisationId
        val currency = checkNotNull(tenants.functionalCurrency(organisation))
        val today =
            tenants.currentBusinessDate(organisation)
                ?: return ContributionArrearsPage(emptyList(), currency, null)

        val found = mutableListOf<ContributionArrears>()
        var after = query.after
        var scanned = 0
        var more: Boolean
        do {
            val batch = members.page(organisation, branches, after, BATCH)
            found += dues.behind(organisation, batch, today)
            scanned += batch.size
            after = batch.lastOrNull()?.memberId
            more = batch.size == BATCH
        } while (more && found.size < query.size && scanned < MOST_SCANNED)

        // Fuller than asked: the next page resumes after the last member shown.
        val shown = found.take(query.size)
        val next =
            when {
                found.size > query.size -> shown.last().member.memberId
                more -> after
                else -> null
            }
        return ContributionArrearsPage(shown, currency, next)
    }

    /** The branches to read, null for every branch, or a refusal that names the permission. */
    private fun readableBranches(
        actor: DepositActor,
        policy: FamilyPolicy,
        branchId: UUID?,
    ): Set<UUID>? {
        val visibility =
            guard.branchVisibility(actor.actorId, actor.organisationId, policy.accountView)
        if (visibility.restriction?.isEmpty() == true ||
            branchId?.let(visibility::covers) == false
        ) {
            throw MissingPermissionException(policy.accountView)
        }
        return branchId?.let(::setOf) ?: visibility.restriction
    }

    private companion object {
        const val BATCH = 200
        const val MOST_SCANNED = 2_000
    }
}
