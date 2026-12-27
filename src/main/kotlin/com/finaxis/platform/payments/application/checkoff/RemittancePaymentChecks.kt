package com.finaxis.platform.payments.application.checkoff

import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.receipt.ReceiptReversalStore
import com.finaxis.platform.payments.application.receipt.ReceiptStore
import com.finaxis.platform.payments.domain.PaymentAmounts
import com.finaxis.platform.payments.domain.ReceiptStatus
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/** Somebody the employer's payment does not cover; a null [amount] is all of their line. */
data class UnpaidLine(
    val lineId: UUID,
    val amount: BigDecimal?,
)

/** Judges whether an employer's payment and its file say the same (#581, ADR 0067 M15). */
@Component
class RemittancePaymentChecks(
    private val remittances: CheckoffRemittanceStore,
    private val receipts: ReceiptStore,
    private val reversals: ReceiptReversalStore,
) {
    /**
     * Holds the payment and returns what stays unpaid, by line. The file less that is exactly the
     * payment, so what the members receive adds up to it.
     */
    fun checked(
        cycle: CheckoffCycle,
        remittance: CheckoffRemittance,
        command: SubmitRemittance,
    ): Map<CheckoffRemittanceLine, BigDecimal> {
        val unpaid = unpaidOf(cycle, remittance, command.unpaid)
        val paid = holdPayment(cycle, command.receiptId)
        val stated = checkNotNull(remittance.total) { "The file was not read." }.amount
        val covered = stated - unpaid.values.fold(BigDecimal.ZERO, BigDecimal::add)
        if (covered.compareTo(paid) != 0) {
            invalid(
                PaymentErrors.REMITTANCE_TOTAL,
                "What the file says, less what stays unpaid, is not the amount of the payment.",
            )
        }
        return unpaid
    }

    private fun holdPayment(
        cycle: CheckoffCycle,
        receiptId: UUID,
    ): BigDecimal {
        val receipt = receipts.find(cycle.organisationId, receiptId, forUpdate = true)
        if (receipt?.status != ReceiptStatus.SPLIT ||
            receipt.employerId != cycle.employerId ||
            receipt.currencyCode != cycle.currencyCode
        ) {
            invalid(
                PaymentErrors.REMITTANCE_RECEIPT_INVALID,
                "No payment of the cycle's employer has this id.",
            )
        }
        if (remittances.isExplained(receipt)) {
            conflict(PaymentErrors.REMITTANCE_RECEIPT_USED, "Another remittance has this payment.")
        }
        if (reversals.isWaitingFor(receipt)) {
            conflict(PaymentErrors.REVERSAL_WAITING, "Undoing this receipt waits for a decision.")
        }
        return receipt.amount
    }

    private fun unpaidOf(
        cycle: CheckoffCycle,
        remittance: CheckoffRemittance,
        stated: List<UnpaidLine>,
    ): Map<CheckoffRemittanceLine, BigDecimal> {
        val lines = remittances.payable(remittance, stated.map { it.lineId })
        val unpaid =
            stated.mapNotNull { entry ->
                lines[entry.lineId]?.let { it to (entry.amount ?: it.amount) }
            }
        val fits =
            unpaid.all { (line, amount) ->
                amount.signum() > 0 &&
                    amount <= line.amount &&
                    PaymentAmounts.fits(amount, cycle.currencyCode)
            }
        if (!fits || unpaid.size != stated.size || lines.size != stated.size) {
            invalid(
                PaymentErrors.REMITTANCE_UNPAID_INVALID,
                "Each unpaid line is one of the file, named once, for at most its amount.",
            )
        }
        return unpaid.toMap()
    }
}
