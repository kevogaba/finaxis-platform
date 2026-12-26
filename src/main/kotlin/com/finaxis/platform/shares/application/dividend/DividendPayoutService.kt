package com.finaxis.platform.shares.application.dividend

import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.transitions.TransitionEventPublisher
import com.finaxis.platform.shares.SharePermissionGuard
import com.finaxis.platform.shares.application.ShareAuditCommands
import com.finaxis.platform.shares.application.account.ShareAccountErrors
import com.finaxis.platform.shares.application.actingFor
import com.finaxis.platform.shares.application.conflict
import com.finaxis.platform.shares.application.query.ShareActor
import com.finaxis.platform.shares.domain.DividendDeclarationStatus
import com.finaxis.platform.shares.domain.DividendPayoutRequested
import com.finaxis.platform.shares.domain.DividendPayoutRoute
import com.finaxis.platform.shares.domain.ShareAuditActions
import com.finaxis.platform.shares.domain.SharePermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Has a posted dividend paid out to the members (#564, ADR 0064 D12). It is an act of its own, not
 * a part of the approval, because the first member paid out makes the dividend final (S21). It may
 * be asked for again, which tries what stayed payable once more.
 */
@Service
@Suppress("LongParameterList") // The collaborators of one act; each is used directly.
@Transactional
class DividendPayoutService(
    private val guard: SharePermissionGuard,
    private val declarations: DividendDeclarationStore,
    private val store: DividendPayoutStore,
    private val steps: DividendPayoutSteps,
    private val mapping: DividendMapping,
    private val events: TransitionEventPublisher,
    private val auditService: AuditService,
) {
    /** Queues the payout of [declarationId], once every product can turn it into shares. */
    fun request(
        actor: ShareActor,
        declarationId: UUID,
    ): DividendDeclaration {
        val organisationId = actor.organisationId
        guard.requireTenantPermission(
            actor.actorId,
            organisationId,
            SharePermissions.DIVIDEND_APPROVE,
        )
        val posted =
            declarations.find(organisationId, declarationId, forUpdate = true)
                ?: throw ResourceNotFoundException()
        if (posted.status != DividendDeclarationStatus.POSTED) {
            conflict(DividendErrors.NOT_POSTED, "The dividend is not posted yet.")
        }
        if (store.owed(posted, after = null, limit = 1).isEmpty()) {
            conflict(DividendErrors.NOTHING_TO_PAY, "Every member was already paid out.")
        }
        store
            .purchases(posted, steps.defaultRoute(organisationId))
            .forEach { mapping.productToBuy(organisationId, it) }
        events.publish(
            DividendPayoutRequested(organisationId, declarationId, uuidV7(), actor.actorId),
        )
        auditService.record(
            ShareAuditCommands.dividend(ShareAuditActions.DIVIDEND_PAY_OUT, actor.actorId, posted),
        )
        return posted
    }
}

/**
 * Pays a posted dividend out in the background, one member's allocation at a time (#564). It checks
 * no permission: only the job of a request calls it, and it acts for the person who asked.
 *
 * An allocation is paid whole or not at all, and once. One that cannot go the way it should, for
 * want of a module that serves the route, under the ownership cap, or because the member is
 * leaving, stays payable to the member and is listed; it holds nobody else up. While nobody was
 * paid anything, no allocation is written, so the dividend can still be reversed.
 */
@Service
class DividendPayoutRunner(
    private val transactions: PostingTransactions,
    private val steps: DividendPayoutSteps,
) {
    /** Pays out what [declarationId] still owes, for [actorId]. */
    fun run(
        organisationId: UUID,
        declarationId: UUID,
        actorId: UUID,
    ) {
        val payout = DividendPayoutId(organisationId, declarationId, actorId)
        var page = steps.owed(payout, after = null)
        while (page.isNotEmpty()) {
            page.forEach { pay(payout, it) }
            page = steps.owed(payout, after = page.last().allocationId)
        }
    }

    private fun pay(
        payout: DividendPayoutId,
        owed: DividendToPay,
    ) {
        val route = owed.chosenRoute ?: steps.defaultRoute(payout.organisationId)
        // What cannot go by the route stays payable, but still pays for the unpaid shares.
        val attempts =
            setOf(route, DividendPayoutRoute.PAYABLE).filter {
                it != DividendPayoutRoute.PAYABLE || owed.arrearsToShares.signum() > 0
            }
        for (attempt in attempts) {
            if (tried(payout, owed, attempt)) return
        }
    }

    /** Pays [owed] by [route] in one posting transaction; false when that cannot be done. */
    private fun tried(
        payout: DividendPayoutId,
        owed: DividendToPay,
        route: DividendPayoutRoute,
    ): Boolean =
        try {
            actingFor(payout.organisationId, payout.actorId, owed.branchId) {
                transactions.execute("Paying a dividend out") {
                    steps.pay(payout, owed.allocationId, route)
                }
            }
            true
        } catch (_: NothingPostedException) {
            false
        } catch (refusal: ApplicationException) {
            if (refusal.code !in STAYS_PAYABLE) throw refusal
            false
        }

    private companion object {
        /** The refusals that concern one member only. */
        val STAYS_PAYABLE =
            setOf(
                ShareAccountErrors.OWNERSHIP_CAP_EXCEEDED,
                ShareAccountErrors.MEMBER_NOT_ELIGIBLE,
                ShareAccountErrors.ACCOUNT_CLOSED,
            )
    }
}
