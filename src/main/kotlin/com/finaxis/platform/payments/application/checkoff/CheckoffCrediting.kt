package com.finaxis.platform.payments.application.checkoff

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.member.MemberStandingStatus
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.actingFor
import com.finaxis.platform.payments.application.query.ActorOnRecord
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.receipt.IncomingMoney
import com.finaxis.platform.payments.application.receipt.NewReceipt
import com.finaxis.platform.payments.application.receipt.Receipt
import com.finaxis.platform.payments.application.receipt.ReceiptBooking
import com.finaxis.platform.payments.application.receipt.ReceiptChecks
import com.finaxis.platform.payments.application.receipt.ReceiptPlace
import com.finaxis.platform.payments.application.receipt.ReceiptStore
import com.finaxis.platform.payments.domain.AllocationPlan
import com.finaxis.platform.payments.domain.CheckoffCycleStatus
import com.finaxis.platform.payments.domain.CheckoffRemittanceStatus
import com.finaxis.platform.payments.domain.ReceiptChannel
import com.finaxis.platform.payments.domain.ReceiptSource
import com.finaxis.platform.payments.domain.ReceiptSplit
import com.finaxis.platform.payments.domain.ReceiptStatus
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** What becomes of one member's part of an employer's payment. */
enum class CreditingMode {
    /** It pays what they owe, in the order of the by-laws. */
    PAY,

    /** It is held for them, because something refused to take it. */
    HOLD,
}

/** Credits one line of a remittance, in its caller's posting transaction. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class CheckoffLineCrediting(
    private val checks: ReceiptChecks,
    private val booking: ReceiptBooking,
    private val receipts: ReceiptStore,
    private val remittances: CheckoffRemittanceStore,
    private val cycles: CheckoffStore,
) {
    /**
     * Makes the member's receipt under the employer's [payment], whose money is in clearing. The
     * money of somebody nobody knows, or who left the society, waits in suspense. A line that has
     * its receipt is passed over.
     *
     * Locks: the member, the line, the business date, then what each product locks.
     */
    fun credit(
        payment: Receipt,
        actor: PaymentActor,
        lineId: UUID,
        mode: CreditingMode,
    ) {
        val organisation = actor.organisationId
        val seen = checkNotNull(remittances.line(organisation, lineId)) { "Unknown line." }
        val memberId =
            seen.memberId
                ?.takeIf { checks.holdMember(actor, it) != MemberStandingStatus.EXITED }
        val line = checkNotNull(remittances.line(organisation, lineId, forUpdate = true))
        if (line.receiptId != null) return
        val today = checks.openDay(organisation)
        val money =
            IncomingMoney(
                actor = actor,
                memberId = memberId,
                branchId = payment.branchId,
                place = ReceiptPlace(),
                amount = line.credited,
                currencyCode = payment.currencyCode,
                reference = "REMITTANCE:${lineId.toString().uppercase()}",
                split = null,
            )
        val plan = memberId?.let { planOf(mode, money, today, it) }
        val receipt =
            booking
                .store(
                    money,
                    plan,
                    NewReceipt(
                        id = uuidV7(), // The entries of its parts name the receipt.
                        number = receipts.nextNumber(organisation),
                        channel = ReceiptChannel.CHECK_OFF,
                        branchId = payment.branchId,
                        settlementAccountId = null,
                        tillSessionId = null,
                        memberId = memberId,
                        employerId = null,
                        parentReceiptId = payment.id,
                        amount = money.amount,
                        currencyCode = payment.currencyCode,
                        businessDate = today,
                        valueDate = payment.valueDate,
                        reference = money.reference,
                        payerReference = null,
                        split = memberId?.let { ReceiptSplit.PRIORITY },
                        settlementJournalId = null,
                        status =
                            if (memberId == null) {
                                ReceiptStatus.IN_SUSPENSE
                            } else {
                                ReceiptStatus.ALLOCATED
                            },
                        source = ReceiptSource.REMITTANCE,
                    ),
                ).receipt
        remittances.markLineCredited(organisation, line, receipt.id)
    }

    private fun planOf(
        mode: CreditingMode,
        money: IncomingMoney,
        today: LocalDate,
        memberId: UUID,
    ): AllocationPlan =
        when (mode) {
            CreditingMode.PAY -> booking.planFor(money, today, memberId)
            CreditingMode.HOLD -> AllocationPlan(emptyList(), money.amount)
        }

    /** Closes a remittance whose every line has its receipt. Locks: the cycle, the remittance. */
    fun finish(
        remittance: CheckoffRemittance,
        actor: PaymentActor,
    ) {
        val organisation = remittance.organisationId
        val cycle =
            checkNotNull(cycles.find(organisation, remittance.cycleId, forUpdate = true))
        val held = checkNotNull(remittances.find(organisation, remittance.id, forUpdate = true))
        if (held.status != CheckoffRemittanceStatus.APPROVED) return
        check(remittances.uncredited(held).isEmpty()) { "A line of the remittance is left." }
        remittances.markCredited(held)
        cycles.mark(cycle, CheckoffCycleStatus.RECONCILED, actor.actorId)
    }
}

/**
 * Credits the members an employer paid for (#581, ADR 0067 M15), run by a job in the name of who
 * approved the remittance, or of who uploaded a file the payment covers. It checks no permission:
 * those acts did, and the job is its one caller.
 *
 * Each member is one posting transaction, so a repeat does only what is left and one member never
 * undoes another. It stops while the business day is closed, and goes on when it is asked again.
 */
@Service
class CheckoffCrediting(
    private val transactions: PostingTransactions,
    private val remittances: CheckoffRemittanceStore,
    private val receipts: ReceiptStore,
    private val crediting: CheckoffLineCrediting,
) {
    /** Credits whoever is left. */
    fun run(
        organisationId: UUID,
        remittanceId: UUID,
    ) {
        val remittance = remittances.find(organisationId, remittanceId) ?: return
        if (remittance.status != CheckoffRemittanceStatus.APPROVED) return
        val receiptId = checkNotNull(remittance.payment).receiptId
        val payment = checkNotNull(receipts.find(organisationId, receiptId))
        val actor =
            ActorOnRecord.of(
                checkNotNull(remittance.decision?.by ?: remittance.uploadedBy),
                organisationId,
            )
        actingFor(organisationId, actor.actorId, payment.branchId) {
            val refused =
                remittances.uncredited(remittance).mapNotNull { lineId ->
                    val refusal = creditedOrHeld(payment, actor, lineId)
                    if (refusal == PaymentErrors.DAY_NOT_OPEN) return@actingFor
                    refusal
                }
            if (refused.isEmpty()) {
                transactions.run("Closing a remittance") { crediting.finish(remittance, actor) }
            }
        }
    }

    /**
     * Credits one line; what refused it even as held money, or null. A product or a permission may
     * refuse a member's money, which is then held for them.
     */
    private fun creditedOrHeld(
        payment: Receipt,
        actor: PaymentActor,
        lineId: UUID,
    ): String? {
        val refused = attempt(payment, actor, lineId, CreditingMode.PAY) ?: return null
        if (refused == PaymentErrors.DAY_NOT_OPEN) return refused
        return attempt(payment, actor, lineId, CreditingMode.HOLD)?.also {
            logger.warn(
                "payments.remittance_line_left organisation={} line={} code={}",
                actor.organisationId,
                lineId,
                it,
            )
        }
    }

    /** The code of what refused the line, or null when nothing did. */
    private fun attempt(
        payment: Receipt,
        actor: PaymentActor,
        lineId: UUID,
        mode: CreditingMode,
    ): String? =
        try {
            transactions.run("Crediting a line of a remittance") {
                crediting.credit(payment, actor, lineId, mode)
            }
            null
        } catch (ex: ApplicationException) {
            // Not a refusal: the same line may pass on the job's next try.
            if (ex.code == PostingErrorCodes.POSTING_RETRIES_EXHAUSTED) throw ex
            ex.code
        }

    private companion object {
        val logger: Logger = LoggerFactory.getLogger(CheckoffCrediting::class.java)
    }
}
