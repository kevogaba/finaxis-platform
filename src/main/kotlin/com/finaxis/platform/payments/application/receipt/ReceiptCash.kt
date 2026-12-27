package com.finaxis.platform.payments.application.receipt

import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.till.HeldTill
import com.finaxis.platform.payments.application.till.NewTillMovement
import com.finaxis.platform.payments.application.till.TillCash
import com.finaxis.platform.payments.application.till.TillSessionStore
import com.finaxis.platform.payments.application.till.TillStore
import com.finaxis.platform.payments.domain.TillMovementType
import com.finaxis.platform.payments.domain.TillSessionStatus
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * The cash of a receipt that is undone (#578, ADR 0067 M7): it goes back out of the till that took
 * it, so only while the session that took it is open. A receipt that is not cash is left alone.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class ReceiptCash(
    private val tills: TillStore,
    private val sessions: TillSessionStore,
    private val cash: TillCash,
) {
    /** The session and till of [receipt], locked: after its member, before the receipt itself. */
    fun lock(receipt: Receipt): HeldTill? =
        receipt.tillSessionId?.let { id ->
            val session = sessions.find(receipt.organisationId, id, forUpdate = true)
            checkNotNull(session) { "A session is never deleted." }
            val till = tills.lock(receipt.organisationId, setOf(session.tillId)).single()
            HeldTill(till, session)
        }

    /** Requires the session of [receipt] to be open, and on [today] when it is given. */
    fun requireInSession(
        receipt: Receipt,
        today: LocalDate? = null,
    ) {
        val session = lock(receipt)?.session ?: return
        val over = today != null && session.businessDate != today
        if (over || session.status != TillSessionStatus.OPEN) {
            conflict(
                PaymentErrors.CASH_SESSION_OVER,
                "Cash is given back only while the session that took it is open.",
            )
        }
    }

    /** Takes the cash of [receipt], whose posting [journalId] undid, out of its till. */
    fun putBack(
        receipt: Receipt,
        journalId: UUID,
        actorId: UUID,
    ) {
        val held = lock(receipt) ?: return
        cash.record(
            held,
            NewTillMovement(
                type = TillMovementType.REVERSAL,
                amount = receipt.amount.negate(),
                businessDate = held.session.businessDate,
                sourceReference = "receipt:${receipt.id}:undone",
                journalEntryId = journalId,
            ),
            actorId,
        )
    }
}
