package com.finaxis.platform.payments.application.till

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.OpeningDetailPosting
import com.finaxis.platform.accounting.OpeningDetailTotal
import com.finaxis.platform.accounting.OpeningSubledgerDetail
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.payments.application.PaymentAuditCommands
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.TillMovementType
import com.finaxis.platform.payments.domain.TillSessionStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/**
 * Answers accounting for the `TELLER_CASH` line of an opening batch (#574, ADR 0067 M10). A society
 * that goes live opens its vault and tills and counts them: the whole count is an excess, because
 * the ledger knows of no cash yet. The batch's line must be the sum of those counts in its branch,
 * and the batch's approval settles them, as the opening balance and not as income.
 *
 * Locks: the sessions, then the tills, each in ascending id.
 */
@Service
class TillOpeningDetail(
    private val openings: TillOpeningStore,
    private val sessions: TillSessionStore,
    private val tills: TillStore,
    private val auditService: AuditService,
) : OpeningSubledgerDetail {
    override val kind = ControlSubledgerKind.TELLER_CASH

    override fun totals(
        organisationId: UUID,
        batchId: UUID,
    ): List<OpeningDetailTotal> =
        openings
            .countedBeforeOpening(organisationId)
            .map { id ->
                val session = checkNotNull(sessions.find(organisationId, id))
                HeldTill(checkNotNull(tills.find(organisationId, session.tillId)), session)
            }.groupBy { it.till.branchId to it.till.currencyCode }
            .map { (scope, held) ->
                // A till is in the functional currency, and cash is a debit.
                val counted = held.sumOf { it.waiting() }
                OpeningDetailTotal(
                    branchId = scope.first,
                    currencyCode = scope.second,
                    signedAmount = counted,
                    signedFunctionalAmount = counted,
                    itemCount = held.size.toLong(),
                )
            }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun posted(posting: OpeningDetailPosting) {
        val organisation = posting.organisationId
        val held = lock(organisation, openings.countedBeforeOpening(organisation))
        held.forEach { counted ->
            val journalId = posting.journalByBranch.getValue(counted.till.branchId)
            tills.move(
                counted.till,
                counted.session,
                NewTillMovement(
                    type = TillMovementType.OPENING,
                    amount = counted.waiting(),
                    businessDate = posting.openingDate,
                    sourceReference = openingReference(posting),
                    journalEntryId = journalId,
                ),
                posting.actorId,
            )
            sessions.approveVariance(counted.session, journalId, posting.actorId)
        }
        record(PaymentAuditActions.TILL_OPENING_POST, posting, held.size)
    }

    /**
     * Takes the cash back. A count whose session is not closed waits again, for the next batch.
     * Refused once any of the tills holds something else than the batch gave it.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun reversed(posting: OpeningDetailPosting) {
        val opened =
            openings.movementsNamed(posting.organisationId, openingReference(posting))
        val held =
            lock(posting.organisationId, opened.map { it.sessionId }).associateBy { it.session.id }
        opened.forEach { movement ->
            val (till, session) = held.getValue(movement.sessionId)
            if (till.cashBalance.compareTo(movement.amount) != 0) {
                conflict(
                    PaymentErrors.OPENING_CASH_MOVED,
                    "A till no longer holds the cash this opening gave it.",
                )
            }
            tills.move(
                till,
                session,
                NewTillMovement(
                    type = TillMovementType.REVERSAL,
                    amount = movement.amount.negate(),
                    businessDate = posting.openingDate,
                    sourceReference = "$REVERSAL_REFERENCE${posting.batchId}",
                    journalEntryId = posting.journalByBranch.getValue(till.branchId),
                ),
                posting.actorId,
            )
            if (session.isSettledBy(movement)) sessions.unsettle(session, posting.actorId)
        }
        record(PaymentAuditActions.TILL_OPENING_REVERSE, posting, opened.size)
    }

    private fun lock(
        organisationId: UUID,
        sessionIds: List<UUID>,
    ): List<HeldTill> {
        val locked =
            sessionIds.sorted().map {
                checkNotNull(sessions.find(organisationId, it, forUpdate = true))
            }
        val byId =
            tills
                .lock(organisationId, locked.map { it.tillId }.toSet())
                .associateBy { it.id }
        return locked.map { HeldTill(byId.getValue(it.tillId), it) }
    }

    private fun record(
        action: String,
        posting: OpeningDetailPosting,
        moved: Int,
    ) {
        if (moved > 0) auditService.record(PaymentAuditCommands.opening(action, posting, moved))
    }

    private fun TillSession.isSettledBy(movement: TillMovement): Boolean =
        status == TillSessionStatus.BALANCING &&
            count?.variance?.approval?.journalEntryId == movement.journalEntryId

    private fun HeldTill.waiting(): BigDecimal =
        checkNotNull(session.count?.variance) { "The session has no excess." }.amount

    private fun openingReference(posting: OpeningDetailPosting) =
        "$OPENING_REFERENCE${posting.batchId}"

    private companion object {
        const val OPENING_REFERENCE = "opening:"
        const val REVERSAL_REFERENCE = "opening-reversal:"
    }
}
