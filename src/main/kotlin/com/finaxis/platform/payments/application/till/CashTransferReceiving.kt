package com.finaxis.platform.payments.application.till

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.PaymentTenantLookup
import com.finaxis.platform.payments.application.PaymentAuditCommands
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.CashTransferStatus
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.TillSessionStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/**
 * The arrival of an approved cash transfer (#570, ADR 0067 M10). The person who holds the
 * destination counts it and confirms; until then the cash is the sender's. That moves it in the
 * ledger and in both tills at once, in the posting transaction of the caller.
 *
 * Locks: the transfer, the sessions, the tills, the business date.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // Each is used directly.
class CashTransferReceiving(
    private val guard: PaymentPermissionGuard,
    private val tenants: PaymentTenantLookup,
    private val tills: TillStore,
    private val transfers: CashTransferStore,
    private val ends: CashTransferEnds,
    private val cash: TillCash,
    private val auditService: AuditService,
) {
    /** Takes in [transferId], of which [counted] arrived: exactly what was sent, or nothing. */
    fun receive(
        actor: PaymentActor,
        transferId: UUID,
        counted: BigDecimal,
    ): CashTransfer {
        val organisation = actor.organisationId
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                organisation,
                PaymentPermissions.SESSION_OPERATE,
            )
        val transfer = transfers.lock(organisation, transferId) ?: throw unseen(visibility)
        val destination = checkNotNull(tills.find(organisation, transfer.toTillId))
        if (!visibility.covers(destination.branchId)) throw unseen(visibility)
        if (transfer.status != CashTransferStatus.APPROVED) {
            conflict(
                PaymentErrors.TRANSFER_NOT_APPROVED,
                "The transfer is not approved, or was received already.",
            )
        }
        val locked = ends.lock(organisation, transfer.fromTillId, transfer.toTillId)
        val to = HeldTill(locked.to, requireHeld(actor, locked))
        if (counted.compareTo(transfer.amount) != 0) {
            conflict(
                PaymentErrors.TRANSFER_MISCOUNTED,
                "What was counted is not what was sent. Count again, or have it cancelled.",
            )
        }
        val journalId = cash.transfer(transfer, locked.from, to, actor.actorId)
        val received = transfers.receive(transfer, journalId, actor.actorId)
        auditService.record(
            PaymentAuditCommands.transfer(
                PaymentAuditActions.TRANSFER_RECEIVE,
                actor.actorId,
                locked.from.till,
                received,
            ),
        )
        return received
    }

    /** The open session of today in which the caller holds the destination, but not the source. */
    private fun requireHeld(
        actor: PaymentActor,
        ends: LockedEnds,
    ): TillSession {
        val today =
            tenants.lockOpenBusinessDate(actor.organisationId)
                ?: conflict(PaymentErrors.DAY_NOT_OPEN, "The business day is not open.")
        val session =
            ends.toSession?.takeIf {
                it.status == TillSessionStatus.OPEN && it.businessDate == today
            } ?: conflict(
                PaymentErrors.SESSION_NOT_OPEN,
                "The till the cash goes to has no open session today.",
            )
        if (session.tellerUserId != actor.actorId) {
            throw ForbiddenOperationException(
                code = PaymentErrors.SESSION_NOT_TELLER,
                safeDetail = "Only the person who holds the till may take cash in.",
            )
        }
        if (ends.from.session.tellerUserId == actor.actorId) {
            throw ForbiddenOperationException(
                code = PaymentErrors.TRANSFER_SAME_HOLDER,
                safeDetail = "Cash goes from one person to another.",
            )
        }
        return session
    }
}
