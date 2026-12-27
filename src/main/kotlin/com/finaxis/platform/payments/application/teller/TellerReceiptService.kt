package com.finaxis.platform.payments.application.teller

import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.receipt.Booking
import com.finaxis.platform.payments.application.receipt.IncomingMoney
import com.finaxis.platform.payments.application.receipt.ReceiptBooking
import com.finaxis.platform.payments.application.receipt.ReceiptChecks
import com.finaxis.platform.payments.application.receipt.ReceiptFact
import com.finaxis.platform.payments.application.receipt.ReceiptPlace
import com.finaxis.platform.payments.application.receipt.ReceiptPosting
import com.finaxis.platform.payments.application.receipt.ReceiptWithParts
import com.finaxis.platform.payments.application.till.HeldTill
import com.finaxis.platform.payments.application.till.NewTillMovement
import com.finaxis.platform.payments.application.till.TillCash
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.PaymentPostingEvent
import com.finaxis.platform.payments.domain.ReceiptChannel
import com.finaxis.platform.payments.domain.RequestedSplit
import com.finaxis.platform.payments.domain.TellerOperation
import com.finaxis.platform.payments.domain.TillMovementType
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Cash a member hands over. What the payer gave is personal data: [toString] leaves it out. */
data class TakeCash(
    val sessionId: UUID,
    val memberId: UUID,
    val amount: BigDecimal,
    /** The number of the deposit slip, or the teller's own name for it, once a session. */
    val reference: String,
    val payerReference: String?,
    /** Null to follow the by-laws. */
    val split: RequestedSplit?,
    /** Needed above the teller's own limit. */
    val approvalId: UUID?,
) {
    override fun toString(): String = "TakeCash(sessionId=$sessionId, memberId=$memberId)"
}

/**
 * Takes cash from a member at the caller's open session (#578, ADR 0067 M10, M11). It is a receipt
 * like any other ([ReceiptBooking]) and a movement of the till, in one posting transaction, which
 * the route opens.
 *
 * Locks: the member, the session, the till, the business date, the approval, then what each
 * product locks.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // The collaborators of one act; each is used directly.
class TellerReceiptService(
    private val guard: PaymentPermissionGuard,
    private val checks: ReceiptChecks,
    private val sessions: TellerSessions,
    private val authority: TellerAuthority,
    private val booking: ReceiptBooking,
    private val posting: ReceiptPosting,
    private val cash: TillCash,
) {
    /** Takes the cash. A repeat of a reference with the same facts answers with the first one. */
    fun record(
        actor: PaymentActor,
        command: TakeCash,
    ): ReceiptWithParts {
        val seen =
            sessions.find(
                actor,
                command.sessionId,
                visibility(actor, PaymentPermissions.RECEIPT_RECORD),
                visibility(actor, PaymentPermissions.SESSION_OPERATE),
            )
        authority.requireKnown(actor.organisationId, command.approvalId)
        val currency = seen.till.currencyCode
        val money =
            IncomingMoney(
                actor = actor,
                memberId = command.memberId,
                branchId = seen.till.branchId,
                place = ReceiptPlace(tillSessionId = command.sessionId),
                amount = checks.amount(command.amount, currency),
                currencyCode = currency,
                reference = checks.reference(command.reference),
                split = command.split,
            )
        booking.requirePayerReference(command.payerReference)
        val standing = checks.holdMember(actor, command.memberId)
        val held = sessions.lockOwn(actor, seen)
        booking.replayOf(money)?.let { return it }
        checks.requireStaying(standing)
        val today = checks.openDay(actor.organisationId)
        sessions.requireServing(held, today)
        requireRoom(held)
        val act = TellerAct(TellerOperation.RECEIPT, command.memberId, null, money.amount, currency)
        val approval = authority.require(actor, held, act, command.approvalId)
        val stored = book(money, command, held, today)
        approval?.let { authority.use(it, held, stored.receipt.id, actor.actorId) }
        return stored
    }

    private fun visibility(
        actor: PaymentActor,
        permission: String,
    ) = guard.mutationBranchVisibility(actor.actorId, actor.organisationId, permission)

    private fun book(
        money: IncomingMoney,
        command: TakeCash,
        held: HeldTill,
        today: LocalDate,
    ): ReceiptWithParts {
        val till = held.till
        val stored =
            booking.book(
                money,
                booking.planFor(money, today, command.memberId),
                Booking(
                    channel = ReceiptChannel.CASH,
                    businessDate = today,
                    valueDate = today,
                    payerReference = command.payerReference?.trim(),
                    event = PaymentPostingEvent.CASH_RECEIVED,
                    mappingSetId = posting.tenantSet(till.organisationId),
                    facts =
                        listOf(
                            ReceiptFact(TillCash.CASH_IN_FACT, till.branchId, till.code),
                            ReceiptFact(ReceiptBooking.RECEIVED, till.branchId),
                        ),
                    note = ", cash at ${till.code}",
                ),
            )
        cash.record(
            held,
            NewTillMovement(
                type = TillMovementType.RECEIPT,
                amount = money.amount,
                businessDate = today,
                sourceReference = "receipt:${stored.receipt.id}",
                journalEntryId = checkNotNull(stored.receipt.settlementJournalId),
            ),
            money.actor.actorId,
        )
        return stored
    }

    /** The cash that takes a till over its limit is taken; the next waits for the vault (M10). */
    private fun requireRoom(held: HeldTill) {
        if (held.till.overLimit) {
            conflict(
                PaymentErrors.TILL_LIMIT_EXCEEDED,
                "The till holds more than its limit; send cash to the vault first.",
            )
        }
    }
}
