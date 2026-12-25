package com.finaxis.platform.shares.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.member.AdmittedMembers
import com.finaxis.platform.shares.SharePermissionGuard
import com.finaxis.platform.shares.ShareTenantLookup
import com.finaxis.platform.shares.application.buildup.MemberBuildupArrears
import com.finaxis.platform.shares.application.buildup.ShareBuildupRules
import com.finaxis.platform.shares.domain.SharePermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Which members to look at, and how many of those behind to answer. */
data class ShareBuildupQuery(
    val branchId: UUID?,
    val after: UUID?,
    val size: Int,
)

/**
 * Members behind with their shares. [next] is where the following page starts, null on the last;
 * a page may hold fewer than were asked for, or none, and still have a next one.
 */
data class ShareBuildupPage(
    val items: List<MemberBuildupArrears>,
    val currencyCode: String?,
    val next: UUID?,
)

/**
 * The gated listing of members behind with their compulsory shares (#560, ADR 0064 S8):
 * `share_account.view` tenant-wide or at the member's home branch, which is their only gate.
 */
@Service
class ShareBuildupQueryService(
    private val guard: SharePermissionGuard,
    private val members: AdmittedMembers,
    private val rules: ShareBuildupRules,
    private val tenants: ShareTenantLookup,
) {
    /**
     * One page by member id. Being behind is worked out, not stored, so it reads on through the
     * register until the page is full, and stops after [MOST_SCANNED] members to stay bounded.
     */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun overdue(
        actor: ShareActor,
        query: ShareBuildupQuery,
    ): ShareBuildupPage {
        val branches = readableBranches(actor, query.branchId)
        requireValidPage(page = 0, size = query.size)
        val today = tenants.currentBusinessDate(actor.organisationId)
        val rule = today?.let { rules.on(actor.organisationId, it) }
        if (today == null || rule == null) return ShareBuildupPage(emptyList(), null, null)

        val found = mutableListOf<MemberBuildupArrears>()
        var after = query.after
        var scanned = 0
        var more: Boolean
        do {
            val batch = members.page(actor.organisationId, branches, after, BATCH)
            found += rules.behind(actor.organisationId, batch, rule, today)
            scanned += batch.size
            after = batch.lastOrNull()?.memberId
            more = batch.size == BATCH
        } while (more && found.size < query.size && scanned < MOST_SCANNED)

        // Fuller than asked: the next page resumes after the last member shown.
        val shown = found.take(query.size)
        val next =
            when {
                found.size > query.size -> shown.last().memberId
                more -> after
                else -> null
            }
        return ShareBuildupPage(shown, rule.currencyCode, next)
    }

    /** The branches to read, null for every branch, or a refusal that names the permission. */
    private fun readableBranches(
        actor: ShareActor,
        branchId: UUID?,
    ): Set<UUID>? {
        val visibility =
            guard.branchVisibility(
                actor.actorId,
                actor.organisationId,
                SharePermissions.ACCOUNT_VIEW,
            )
        if (visibility.restriction?.isEmpty() == true ||
            branchId?.let(visibility::covers) == false
        ) {
            throw MissingPermissionException(SharePermissions.ACCOUNT_VIEW)
        }
        return branchId?.let(::setOf) ?: visibility.restriction
    }

    private companion object {
        const val BATCH = 200
        const val MOST_SCANNED = 2_000
    }
}
