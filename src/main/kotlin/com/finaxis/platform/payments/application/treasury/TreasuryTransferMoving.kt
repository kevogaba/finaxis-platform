package com.finaxis.platform.payments.application.treasury

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.TreasuryAuditCommands
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.receipt.ReceiptEntry
import com.finaxis.platform.payments.application.receipt.ReceiptFact
import com.finaxis.platform.payments.application.receipt.ReceiptPosting
import com.finaxis.platform.payments.application.requirePaymentReason
import com.finaxis.platform.payments.application.till.HeldTill
import com.finaxis.platform.payments.application.till.NewTillMovement
import com.finaxis.platform.payments.application.till.TillCash
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.CashTransferStatus
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.PaymentPostingEvent
import com.finaxis.platform.payments.domain.PaymentReferences
import com.finaxis.platform.payments.domain.StatementDirection
import com.finaxis.platform.payments.domain.TillMovementType
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What shows that a transfer arrived: a vault's count, or the line of an account's statement. */
data class TreasuryArrival(
    val counted: BigDecimal?,
    val statementLineId: UUID?,
)

/** A transfer, locked, and the end an act is about. */
private data class Leg(
    val transfer: TreasuryTransfer,
    val place: EndPlace,
)

/** One of the two postings of a transfer, made at the end [leg] is about. */
private data class Step(
    val leg: Leg,
    val event: PaymentPostingEvent,
    val key: String,
    val facts: List<ReceiptFact>,
)

/**
 * The way of an approved treasury transfer through the ledger (#576, ADR 0067 M10): it is in
 * transit once it was sent, and there once it arrived, which a vault's holder counts and the
 * statement of a bank account or float shows. A transfer that was sent is called off by undoing
 * what sent it. Every act joins the posting transaction of its caller.
 *
 * Locks: the transfer, the business date, the vault's session and till, the statement line.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class TreasuryTransferMoving(
    private val guard: PaymentPermissionGuard,
    private val transfers: TreasuryTransferStore,
    private val ends: TreasuryEnds,
    private val posting: ReceiptPosting,
    private val cash: TillCash,
    private val auditService: AuditService,
) {
    /** Sends an approved transfer; the holder of a vault hands its cash over. */
    fun send(
        actor: PaymentActor,
        transferId: UUID,
        reference: String?,
    ): TreasuryTransfer {
        val leg = lock(actor, transferId, PaymentPermissions.TRANSFER_REQUEST) { it.from }
        requireStatus(
            leg.transfer,
            CashTransferStatus.APPROVED,
            PaymentErrors.TRANSFER_NOT_APPROVED,
        )
        val stated = reference?.let { stated(it) }
        val to = checkNotNull(ends.find(actor.organisationId, leg.transfer.to))
        ends.requireSharedTransit(actor.organisationId, listOf(leg.place, to))
        val today = ends.openDay(actor.organisationId)
        val held = heldVault(actor, leg.place, today)
        val branch = leg.place.branchId
        val journalId =
            post(
                actor,
                Step(
                    leg,
                    if (held == null) {
                        PaymentPostingEvent.TRANSFER_SENT
                    } else {
                        PaymentPostingEvent.VAULT_CASH_SENT
                    },
                    "$REFERENCE$transferId:sent",
                    listOf(
                        ReceiptFact(SENT_FACT, branch, leg.place.code),
                        ReceiptFact(TRANSIT_IN_FACT, branch),
                    ),
                ),
            )
        held?.let {
            move(actor, it, leg, TillMovementType.TRANSFER_OUT, today to journalId)
        }
        val after = transfers.send(leg.transfer, journalId, stated, actor.actorId)
        audit(PaymentAuditActions.TREASURY_SEND, actor, after, branch)
        return after
    }

    /** Takes in a transfer that was sent, once [arrival] shows that all of it is there. */
    fun receive(
        actor: PaymentActor,
        transferId: UUID,
        arrival: TreasuryArrival,
    ): TreasuryTransfer {
        val leg = lock(actor, transferId, PaymentPermissions.TRANSFER_REQUEST) { it.to }
        val transfer = leg.transfer
        requireStatus(transfer, CashTransferStatus.SENT, PaymentErrors.TRANSFER_NOT_SENT)
        val sentJournalId = checkNotNull(transfer.sentJournalId)
        ends.requireSameTransit(actor.organisationId, leg.place, sentJournalId)
        val today = ends.openDay(actor.organisationId)
        val held = heldVault(actor, leg.place, today)
        val lineId = if (held == null) shownBy(transfer, arrival) else null
        if (held != null && arrival.counted?.compareTo(transfer.amount) != 0) {
            conflict(
                PaymentErrors.TRANSFER_MISCOUNTED,
                "What was counted is not what was sent. Count again, or have it cancelled.",
            )
        }
        val from = checkNotNull(ends.find(actor.organisationId, transfer.from))
        val journalId =
            post(
                actor,
                Step(
                    leg,
                    if (held == null) {
                        PaymentPostingEvent.TRANSFER_RECEIVED
                    } else {
                        PaymentPostingEvent.VAULT_CASH_RECEIVED
                    },
                    "$REFERENCE$transferId:received",
                    listOf(
                        ReceiptFact(TRANSIT_OUT_FACT, from.branchId),
                        ReceiptFact(RECEIVED_FACT, leg.place.branchId, leg.place.code),
                    ),
                ),
            )
        held?.let { move(actor, it, leg, TillMovementType.TRANSFER_IN, today to journalId) }
        lineId?.let { transfers.matchLine(transfer, it) }
        val after = transfers.receive(transfer, journalId, actor.actorId)
        audit(PaymentAuditActions.TREASURY_RECEIVE, actor, after, from.branchId)
        return after
    }

    /**
     * Calls an approved transfer off, with a reason. One that was sent goes back where it left,
     * into the vault of today's session when it left one.
     */
    fun cancel(
        actor: PaymentActor,
        transferId: UUID,
        reason: String?,
    ): TreasuryTransfer {
        val leg = lock(actor, transferId, PaymentPermissions.TRANSFER_APPROVE) { it.from }
        val stated = requirePaymentReason(reason)
        val branch = leg.place.branchId
        val sent = leg.transfer.sentJournalId
        if (leg.transfer.status == CashTransferStatus.SENT) {
            val today = ends.openDay(actor.organisationId)
            val held =
                (leg.place as? EndPlace.Vault)?.let {
                    ends.holdVault(actor.organisationId, it.till.id, today, holder = null)
                }
            val journalId =
                posting.reverse(
                    actor.organisationId,
                    actor.actorId,
                    branch,
                    checkNotNull(sent),
                    "Treasury transfer cancelled",
                )
            held?.let { move(actor, it, leg, TillMovementType.REVERSAL, today to journalId) }
        } else {
            requireStatus(
                leg.transfer,
                CashTransferStatus.APPROVED,
                PaymentErrors.TRANSFER_NOT_APPROVED,
            )
        }
        val after = transfers.cancel(leg.transfer, stated, actor.actorId)
        audit(PaymentAuditActions.TREASURY_CANCEL, actor, after, branch)
        return after
    }

    /** Locks the transfer for an act at the end [of] names, authorised there. */
    private fun lock(
        actor: PaymentActor,
        transferId: UUID,
        permission: String,
        of: (TreasuryTransfer) -> TreasuryEnd,
    ): Leg {
        val organisation = actor.organisationId
        val visibility = guard.mutationBranchVisibility(actor.actorId, organisation, permission)
        val transfer =
            transfers.find(organisation, transferId, forUpdate = true) ?: throw unseen(visibility)
        val place = checkNotNull(ends.find(organisation, of(transfer)))
        if (!visibility.covers(place.branchId)) throw unseen(visibility)
        return Leg(transfer, place)
    }

    private fun requireStatus(
        transfer: TreasuryTransfer,
        status: CashTransferStatus,
        code: String,
    ) {
        if (transfer.status != status) conflict(code, "The transfer is not ${status.name}.")
    }

    private fun stated(reference: String): String =
        PaymentReferences.normalised(reference)
            ?: invalid(PaymentErrors.TRANSFER_INVALID, "A reference is 1 to 100 characters.")

    /** The vault at [place] in the hands of [actor], or null when [place] is an account. */
    private fun heldVault(
        actor: PaymentActor,
        place: EndPlace,
        today: LocalDate,
    ): HeldTill? =
        (place as? EndPlace.Vault)?.let {
            ends.holdVault(actor.organisationId, it.till.id, today, actor.actorId)
        }

    /** The unexplained line of the receiving account's statement that shows the arrival. */
    private fun shownBy(
        transfer: TreasuryTransfer,
        arrival: TreasuryArrival,
    ): UUID {
        val line = arrival.statementLineId?.let { transfers.lockLine(transfer.organisationId, it) }
        val shows =
            line != null &&
                line.unmatched &&
                line.settlementAccountId == transfer.to.id &&
                line.direction == StatementDirection.IN &&
                line.amount.compareTo(transfer.amount) == 0
        if (!shows) {
            conflict(
                PaymentErrors.TRANSFER_NOT_SHOWN,
                "Name a line of the account's statement, not explained yet, that shows the amount.",
            )
        }
        return checkNotNull(line).id
    }

    private fun post(
        actor: PaymentActor,
        step: Step,
    ): UUID {
        val (transfer, place) = step.leg
        val receipt =
            posting.post(
                ReceiptEntry(
                    organisationId = actor.organisationId,
                    actorId = actor.actorId,
                    branchId = place.branchId,
                    event = step.event,
                    mappingSetId = ends.mappingSetOf(actor.organisationId, place),
                    sourceId = transfer.id,
                    key = step.key,
                    amount = transfer.amount,
                    currencyCode = transfer.currencyCode,
                    facts = step.facts,
                    narrative = "Treasury transfer at ${place.code}",
                ),
            )
        check(!receipt.replayed) { "A step of a transfer that was not made was posted before." }
        return receipt.journals.single { it.branchId == place.branchId }.journalEntryId
    }

    private fun move(
        actor: PaymentActor,
        held: HeldTill,
        leg: Leg,
        type: TillMovementType,
        posted: Pair<LocalDate, UUID>,
    ) {
        val out = type == TillMovementType.TRANSFER_OUT
        val amount = leg.transfer.amount
        val undone = if (type == TillMovementType.REVERSAL) ":cancelled" else ""
        cash.record(
            held,
            NewTillMovement(
                type = type,
                amount = if (out) amount.negate() else amount,
                businessDate = posted.first,
                sourceReference = "$REFERENCE${leg.transfer.id}$undone",
                journalEntryId = posted.second,
            ),
            actor.actorId,
        )
    }

    private fun audit(
        action: String,
        actor: PaymentActor,
        transfer: TreasuryTransfer,
        branchId: UUID,
    ) = auditService.record(
        TreasuryAuditCommands.transfer(action, actor.actorId, branchId, transfer),
    )

    private companion object {
        const val REFERENCE = "treasury-transfer:"
        const val SENT_FACT = "MONEY_SENT"
        const val TRANSIT_IN_FACT = "TRANSIT_IN"
        const val TRANSIT_OUT_FACT = "TRANSIT_OUT"
        const val RECEIVED_FACT = "MONEY_RECEIVED"
    }
}
