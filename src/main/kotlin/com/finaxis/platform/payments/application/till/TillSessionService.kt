package com.finaxis.platform.payments.application.till

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.payments.PaymentBranchVisibility
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.PaymentTenantLookup
import com.finaxis.platform.payments.application.PaymentAuditCommands
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.requirePaymentReason
import com.finaxis.platform.payments.application.teller.TellerApprovalStore
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.CashCount
import com.finaxis.platform.payments.domain.CashCounting
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.TillKind
import com.finaxis.platform.payments.domain.TillSessionStatus
import com.finaxis.platform.payments.domain.TillStatus
import com.finaxis.platform.payments.domain.TillVarianceStatus
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * The days of the people who hold the tills (#570, ADR 0067 M10). One person holds one till on one
 * business date. They open it, count it at the end and close it; only another person, who
 * supervises, may open it again, on the same day. An excess or shortage waits for its approval
 * (#574), and a teller's till closes empty.
 *
 * Locks: the session, the till, the business date.
 */
@Service
@Transactional
class TillSessionService(
    private val guard: PaymentPermissionGuard,
    private val tenants: PaymentTenantLookup,
    private val tills: TillStore,
    private val sessions: TillSessionStore,
    private val tellerApprovals: TellerApprovalStore,
    private val auditService: AuditService,
) {
    /** Takes the till for the open business day. */
    fun open(
        actor: PaymentActor,
        tillId: UUID,
    ): TillSession {
        val visibility = visibility(actor, PaymentPermissions.SESSION_OPERATE)
        val till =
            tills
                .lock(actor.organisationId, setOf(tillId))
                .singleOrNull()
                ?.takeIf { visibility.covers(it.branchId) }
                ?: throw unseen(visibility)
        if (till.status != TillStatus.ACTIVE) {
            conflict(PaymentErrors.TILL_CLOSED, "The till is closed.")
        }
        val today = openDay(actor)
        val session =
            try {
                sessions.open(till, actor.actorId, today)
            } catch (duplicate: DuplicateKeyException) {
                throw duplicate.asSessionConflict()
            }
        audit(PaymentAuditActions.SESSION_OPEN, actor, till, session)
        return session
    }

    /**
     * Counts the cash of the caller's open session, which then takes no more. A difference needs a
     * [reason] and waits for another person's approval.
     */
    fun count(
        actor: PaymentActor,
        sessionId: UUID,
        counts: List<CashCount>,
        reason: String?,
    ): TillSession {
        val (till, session) = lockOwn(actor, sessionId, TillSessionStatus.OPEN)
        val known = tenants.cashDenominations(actor.organisationId)
        if (!CashCounting.isValid(counts, known, till.currencyCode)) {
            invalid(
                PaymentErrors.COUNT_INVALID,
                "Each note or coin is one the society counts, is named once and has a count " +
                    "above zero.",
            )
        }
        val counted = CashCounting.total(counts)
        val difference = counted - till.cashBalance
        val variance =
            if (difference.signum() == 0) {
                null
            } else {
                TillVariance(difference, TillVarianceStatus.PENDING, requirePaymentReason(reason))
            }
        val after =
            sessions.count(
                session,
                TillCount(till.cashBalance, counted, counts, variance),
                actor.actorId,
            )
        audit(PaymentAuditActions.SESSION_COUNT, actor, till, after)
        return after
    }

    /**
     * Drops the count of the caller's session, which then takes cash again: to count once more, or
     * to serve on. Not once the difference was approved, for that is posted.
     */
    fun resume(
        actor: PaymentActor,
        sessionId: UUID,
    ): TillSession {
        val (till, session) = lockOwn(actor, sessionId, TillSessionStatus.BALANCING)
        requireToday(session, openDay(actor))
        if (session.count?.variance?.status == TillVarianceStatus.APPROVED) {
            conflict(PaymentErrors.SESSION_NOT_OPEN, "The difference was approved and posted.")
        }
        val after = sessions.resume(session, actor.actorId)
        audit(PaymentAuditActions.SESSION_RESUME, actor, till, after)
        return after
    }

    /** Ends the caller's counted session: a till is empty, a vault holds what was counted. */
    fun close(
        actor: PaymentActor,
        sessionId: UUID,
    ): TillSession {
        val (till, session) = lockOwn(actor, sessionId, TillSessionStatus.BALANCING)
        val count = checkNotNull(session.count)
        if (count.variance?.status == TillVarianceStatus.PENDING) {
            conflict(PaymentErrors.VARIANCE_PENDING, "The difference waits for its approval.")
        }
        if (till.kind == TillKind.TILL && till.cashBalance.signum() != 0) {
            conflict(PaymentErrors.TILL_NOT_EMPTY, "The till still holds cash for the vault.")
        }
        if (till.kind == TillKind.VAULT && till.cashBalance.compareTo(count.counted) != 0) {
            conflict(PaymentErrors.COUNT_OUTDATED, "The vault no longer holds what was counted.")
        }
        tellerApprovals.expire(session, actor.actorId)
        val after = sessions.close(session, actor.actorId)
        audit(PaymentAuditActions.SESSION_CLOSE, actor, till, after)
        return after
    }

    /** Opens another person's closed session again on its own business date, with a reason. */
    fun reopen(
        actor: PaymentActor,
        sessionId: UUID,
        reason: String?,
    ): TillSession {
        val visibility = visibility(actor, PaymentPermissions.SESSION_SUPERVISE)
        val (till, session) = lock(actor, sessionId, visibility)
        val stated = requirePaymentReason(reason)
        if (session.tellerUserId == actor.actorId) {
            val code = PaymentErrors.SESSION_SELF_REOPEN
            auditService.recordIndependently(
                PaymentAuditCommands.session(
                    PaymentAuditActions.SESSION_REOPEN,
                    actor.actorId,
                    till,
                    session,
                    refusalCode = code,
                ),
            )
            throw ForbiddenOperationException(
                code = code,
                safeDetail = "Another person reopens your session.",
            )
        }
        requireStatus(session, TillSessionStatus.CLOSED)
        if (till.status != TillStatus.ACTIVE) {
            conflict(PaymentErrors.TILL_CLOSED, "The till is closed.")
        }
        requireToday(session, openDay(actor))
        val after =
            try {
                sessions.reopen(session, stated, actor.actorId)
            } catch (duplicate: DuplicateKeyException) {
                throw duplicate.asSessionConflict()
            }
        audit(PaymentAuditActions.SESSION_REOPEN, actor, till, after)
        return after
    }

    private fun lockOwn(
        actor: PaymentActor,
        sessionId: UUID,
        status: TillSessionStatus,
    ): HeldTill {
        val visibility = visibility(actor, PaymentPermissions.SESSION_OPERATE)
        val (till, session) = lock(actor, sessionId, visibility)
        if (session.tellerUserId != actor.actorId) {
            throw ForbiddenOperationException(
                code = PaymentErrors.SESSION_NOT_TELLER,
                safeDetail = "Only the person who holds the till may do this.",
            )
        }
        requireStatus(session, status)
        return HeldTill(till, session)
    }

    private fun lock(
        actor: PaymentActor,
        sessionId: UUID,
        visibility: PaymentBranchVisibility,
    ): HeldTill {
        val session =
            sessions.find(actor.organisationId, sessionId, forUpdate = true)
                ?: throw unseen(visibility)
        val till = tills.lock(actor.organisationId, setOf(session.tillId)).single()
        if (!visibility.covers(till.branchId)) throw unseen(visibility)
        return HeldTill(till, session)
    }

    private fun requireStatus(
        session: TillSession,
        status: TillSessionStatus,
    ) {
        if (session.status != status) {
            conflict(PaymentErrors.SESSION_NOT_OPEN, "The session is ${session.status}.")
        }
    }

    private fun requireToday(
        session: TillSession,
        today: LocalDate,
    ) {
        if (session.businessDate != today) {
            conflict(PaymentErrors.SESSION_NOT_OPEN, "The session's business date has passed.")
        }
    }

    private fun openDay(actor: PaymentActor): LocalDate =
        tenants.lockOpenBusinessDate(actor.organisationId)
            ?: conflict(PaymentErrors.DAY_NOT_OPEN, "The business day is not open.")

    private fun DuplicateKeyException.asSessionConflict(): ConflictException =
        if (mostSpecificCause.message.orEmpty().contains(TILL_INDEX)) {
            ConflictException(
                code = PaymentErrors.TILL_IN_SESSION,
                safeDetail = "The till has a session that is not closed.",
                cause = this,
            )
        } else {
            ConflictException(
                code = PaymentErrors.TELLER_SESSION_EXISTS,
                safeDetail = "You already had a session on this business date.",
                cause = this,
            )
        }

    private fun visibility(
        actor: PaymentActor,
        permission: String,
    ) = guard.mutationBranchVisibility(actor.actorId, actor.organisationId, permission)

    private fun audit(
        action: String,
        actor: PaymentActor,
        till: Till,
        session: TillSession,
    ) = auditService.record(PaymentAuditCommands.session(action, actor.actorId, till, session))

    private companion object {
        const val TILL_INDEX = "uq_till_session_open_till"
    }
}
