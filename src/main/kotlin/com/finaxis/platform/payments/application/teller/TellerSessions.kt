package com.finaxis.platform.payments.application.teller

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.payments.PaymentBranchVisibility
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.till.HeldTill
import com.finaxis.platform.payments.application.till.TillSessionStore
import com.finaxis.platform.payments.application.till.TillStore
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.TillKind
import com.finaxis.platform.payments.domain.TillSessionStatus
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * The till a teller serves members at (#578). Locks: the session, then the till, both after the
 * member and before anything the act changes (ADR 0067 M19).
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class TellerSessions(
    private val tills: TillStore,
    private val sessions: TillSessionStore,
) {
    /** The session and its till, unlocked, at a branch each of [visible] covers. */
    fun find(
        actor: PaymentActor,
        sessionId: UUID,
        vararg visible: PaymentBranchVisibility,
    ): HeldTill {
        val session = sessions.find(actor.organisationId, sessionId)
        val till = session?.let { tills.find(actor.organisationId, it.tillId) }
        visible.forEach { if (till == null || !it.covers(till.branchId)) throw unseen(it) }
        return HeldTill(checkNotNull(till), checkNotNull(session))
    }

    /** The same session and till, locked. Only the person who holds the till gets past this. */
    fun lockOwn(
        actor: PaymentActor,
        seen: HeldTill,
    ): HeldTill {
        if (seen.session.tellerUserId != actor.actorId) {
            throw ForbiddenOperationException(
                code = PaymentErrors.SESSION_NOT_TELLER,
                safeDetail = "Only the person who holds the till may do this.",
            )
        }
        return lock(seen)
    }

    /** The same session and till, locked. */
    fun lock(seen: HeldTill): HeldTill {
        val organisation = seen.till.organisationId
        val session = sessions.find(organisation, seen.session.id, forUpdate = true)
        return HeldTill(
            session = checkNotNull(session) { "A session is never deleted." },
            till = tills.lock(organisation, setOf(seen.till.id)).single(),
        )
    }

    /** Requires a teller's till whose session is open on [today]. */
    fun requireServing(
        held: HeldTill,
        today: LocalDate,
    ) {
        if (held.till.kind != TillKind.TILL) {
            conflict(PaymentErrors.TILL_NOT_FOR_MEMBERS, "A vault serves no member.")
        }
        if (held.session.status != TillSessionStatus.OPEN || held.session.businessDate != today) {
            conflict(PaymentErrors.SESSION_NOT_OPEN, "The session is not open today.")
        }
    }
}
