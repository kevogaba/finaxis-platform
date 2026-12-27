package com.finaxis.platform.payments.application.till

import com.finaxis.platform.payments.PaymentTenantLookup
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.domain.PaymentAmounts
import com.finaxis.platform.payments.domain.TillKind
import com.finaxis.platform.payments.domain.TillSessionStatus
import com.finaxis.platform.payments.domain.TillStatus
import com.finaxis.platform.payments.domain.TillVarianceStatus
import org.springframework.stereotype.Component
import java.util.UUID

/** Where cash leaves, in somebody's hands, and the till it goes to. */
data class LockedEnds(
    val from: HeldTill,
    val to: Till,
    val toSession: TillSession?,
)

/** Locks the two ends of a cash transfer and holds them to its rules (ADR 0067 M10). */
@Component
class CashTransferEnds(
    private val tills: TillStore,
    private val sessions: TillSessionStore,
    private val tenants: PaymentTenantLookup,
) {
    /**
     * Requires the open business day, held until the transaction ends: a transfer that waits stops
     * the day from ending (#582).
     */
    fun requireOpenDay(organisationId: UUID) {
        tenants.lockOpenBusinessDate(organisationId)
            ?: conflict(PaymentErrors.DAY_NOT_OPEN, "The business day is not open.")
    }

    /**
     * Both ends, able to take part in [transfer] now: two different active tills of one currency,
     * the source in the hands of somebody who may send and with the cash in it, and room for it at
     * the destination.
     */
    fun lockForDecision(
        organisationId: UUID,
        transfer: NewCashTransfer,
    ): LockedEnds {
        val locked = lock(organisationId, transfer.fromTillId, transfer.toTillId)
        val currency = locked.from.till.currencyCode
        if (locked.to.currencyCode != currency ||
            transfer.amount.signum() <= 0 ||
            !PaymentAmounts.fits(transfer.amount, currency)
        ) {
            invalid(
                PaymentErrors.TRANSFER_INVALID,
                "The tills are in one currency and the amount is above zero in it.",
            )
        }
        if (locked.from.till.cashBalance < transfer.amount) {
            conflict(PaymentErrors.CASH_INSUFFICIENT, "The till holds less than the transfer.")
        }
        val limit = locked.to.cashLimit
        if (limit != null && locked.to.cashBalance + transfer.amount > limit) {
            conflict(
                PaymentErrors.TILL_LIMIT_EXCEEDED,
                "The transfer would put more in the till than its limit.",
            )
        }
        return locked
    }

    /** Locks the live sessions and then the two tills, and checks who holds the source. */
    fun lock(
        organisationId: UUID,
        fromTillId: UUID,
        toTillId: UUID,
    ): LockedEnds {
        val ids = setOf(fromTillId, toTillId)
        if (ids.size == 1) invalidEnds()
        val live = sessions.lockLive(organisationId, ids).associateBy { it.tillId }
        val locked = tills.lock(organisationId, ids).associateBy { it.id }
        val from = locked[fromTillId] ?: invalidEnds()
        val to = locked[toTillId] ?: invalidEnds()
        if (locked.values.any { it.status != TillStatus.ACTIVE }) {
            conflict(PaymentErrors.TILL_CLOSED, "The till is closed.")
        }
        val session = live[fromTillId]?.takeIf { it.maySend(from.kind) }
        if (session == null) {
            conflict(
                PaymentErrors.SESSION_NOT_OPEN,
                "Nobody holds the till the cash leaves, or its count is not settled.",
            )
        }
        return LockedEnds(HeldTill(from, session), to, live[toTillId])
    }

    /**
     * A teller's till is emptied after its count, once no difference waits. A vault is not: it
     * keeps what was counted.
     */
    private fun TillSession.maySend(kind: TillKind): Boolean =
        status == TillSessionStatus.OPEN ||
            (kind == TillKind.TILL && count?.variance?.status != TillVarianceStatus.PENDING)

    private fun invalidEnds(): Nothing =
        invalid(PaymentErrors.TRANSFER_INVALID, "Cash moves between two tills of the society.")
}
