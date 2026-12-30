package com.finaxis.platform.payments.application.till

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.payments.PaymentBranchVisibility
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.PaymentTenantLookup
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.PaymentPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What a teller's own page shows of their day. */
data class MyTill(
    /** Null for a society that has no business date yet. */
    val businessDate: LocalDate?,
    /** The notes and coins the society counts; empty when it states none. */
    val denominations: List<BigDecimal>,
    val held: HeldTill?,
    val totals: List<TillMovementTotal>,
)

/**
 * The reads of tills, their sessions and movements and the transfers between them (#570), in the
 * branches where the caller holds `till.view`. A transfer is read where either of its ends is.
 */
@Service
@Transactional(readOnly = true)
class TillQueryService(
    private val guard: PaymentPermissionGuard,
    private val tenants: PaymentTenantLookup,
    private val tills: TillStore,
    private val movements: TillMovementReader,
    private val sessions: TillSessionStore,
    private val transfers: CashTransferStore,
) {
    /** A page of tills by code. A branch the caller may not read is refused. */
    @GatedRead
    fun tills(
        actor: PaymentActor,
        filter: TillFilter,
        page: Int,
        size: Int,
    ): PaymentPage<Till> {
        val visibility = visibility(actor)
        requireValidPage(page, size)
        filter.branchId?.let { if (!visibility.covers(it)) throw unseen(visibility) }
        return tills.list(actor.organisationId, filter, visibility.restriction, page, size)
    }

    /** One till. */
    @GatedRead
    fun till(
        actor: PaymentActor,
        tillId: UUID,
    ): Till {
        val visibility = visibility(actor)
        return visible(actor, tillId, visibility)
    }

    /** A page of a till's sessions, latest first. */
    @GatedRead
    fun sessions(
        actor: PaymentActor,
        tillId: UUID,
        page: Int,
        size: Int,
    ): PaymentPage<TillSession> {
        val visibility = visibility(actor)
        visible(actor, tillId, visibility)
        requireValidPage(page, size)
        return sessions.list(actor.organisationId, tillId, page, size)
    }

    /**
     * The till [actor] holds: the session they still have to close, or else theirs of the current
     * business date. Null when they have neither, or may no longer read that till.
     */
    @GatedRead
    fun mine(actor: PaymentActor): MyTill {
        val visibility = visibility(actor)
        val organisation = actor.organisationId
        val today = tenants.currentBusinessDate(organisation)
        val held =
            sessions.current(organisation, actor.actorId, today)?.let { session ->
                tills
                    .find(organisation, session.tillId)
                    ?.takeIf { visibility.covers(it.branchId) }
                    ?.let { HeldTill(it, session) }
            }
        return MyTill(
            businessDate = today,
            denominations = tenants.cashDenominations(organisation),
            held = held,
            totals = held?.let { movements.totals(organisation, it.session.id) }.orEmpty(),
        )
    }

    /** One session. */
    @GatedRead
    fun session(
        actor: PaymentActor,
        sessionId: UUID,
    ): TillSession {
        val visibility = visibility(actor)
        return visibleSession(actor, sessionId, visibility)
    }

    /** A page of a session's movements, in the order they were made, or [newestFirst]. */
    @GatedRead
    fun movements(
        actor: PaymentActor,
        sessionId: UUID,
        newestFirst: Boolean,
        page: Int,
        size: Int,
    ): PaymentPage<TillMovement> {
        val visibility = visibility(actor)
        visibleSession(actor, sessionId, visibility)
        requireValidPage(page, size)
        return movements.movements(actor.organisationId, sessionId, newestFirst, page, size)
    }

    /** A page of cash transfers, latest first. */
    @GatedRead
    fun transfers(
        actor: PaymentActor,
        filter: CashTransferFilter,
        page: Int,
        size: Int,
    ): PaymentPage<CashTransfer> {
        val visibility = visibility(actor)
        requireValidPage(page, size)
        return transfers.list(actor.organisationId, filter, visibility.restriction, page, size)
    }

    /** One cash transfer. */
    @GatedRead
    fun transfer(
        actor: PaymentActor,
        transferId: UUID,
    ): CashTransfer {
        val visibility = visibility(actor)
        val organisation = actor.organisationId
        return transfers
            .find(organisation, transferId)
            ?.takeIf { found ->
                listOf(found.fromTillId, found.toTillId).any { end ->
                    tills.find(organisation, end)?.let { visibility.covers(it.branchId) } == true
                }
            } ?: throw unseen(visibility)
    }

    private fun visible(
        actor: PaymentActor,
        tillId: UUID,
        visibility: PaymentBranchVisibility,
    ): Till =
        tills.find(actor.organisationId, tillId)?.takeIf { visibility.covers(it.branchId) }
            ?: throw unseen(visibility)

    private fun visibleSession(
        actor: PaymentActor,
        sessionId: UUID,
        visibility: PaymentBranchVisibility,
    ): TillSession {
        val session =
            sessions.find(actor.organisationId, sessionId) ?: throw unseen(visibility)
        visible(actor, session.tillId, visibility)
        return session
    }

    private fun visibility(actor: PaymentActor): PaymentBranchVisibility {
        val visibility =
            guard.branchVisibility(
                actor.actorId,
                actor.organisationId,
                PaymentPermissions.TILL_VIEW,
            )
        if (visibility.restriction?.isEmpty() == true) {
            throw MissingPermissionException(PaymentPermissions.TILL_VIEW)
        }
        return visibility
    }
}
