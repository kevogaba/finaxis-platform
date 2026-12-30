package com.finaxis.platform.payments.application.checkoff

import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.receipt.ReceiptReversalStore
import com.finaxis.platform.payments.application.receipt.ReceiptStore
import com.finaxis.platform.payments.domain.PaymentAmounts
import com.finaxis.platform.payments.domain.PayrollNumbers
import com.finaxis.platform.payments.domain.ReceiptStatus
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/**
 * Somebody the employer's payment does not cover, by their line or by what the employer calls
 * them; a null [amount] is all of their line. [toString] shows nobody and no amount.
 */
data class UnpaidLine(
    val lineId: UUID?,
    val payrollNumber: String?,
    val amount: BigDecimal?,
) {
    override fun toString(): String = "UnpaidLine(lineId=$lineId)"
}

/** Judges whether an employer's payment and its file say the same (#581, ADR 0067 M15). */
@Component
class RemittancePaymentChecks(
    private val remittances: CheckoffRemittanceStore,
    private val receipts: ReceiptStore,
    private val reversals: ReceiptReversalStore,
    private val files: CheckoffRemittanceFileReader,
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
        val unpaid = unpaidOf(cycle, remittance, command)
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
        command: SubmitRemittance,
    ): Map<CheckoffRemittanceLine, BigDecimal> {
        if (command.unpaid.isEmpty() && command.unpaidVariances.isEmpty()) return emptyMap()
        val payable = remittances.payable(remittance)
        val lineOf = finder(cycle, remittance, payable, command.unpaid)
        val unpaid = LinkedHashMap<CheckoffRemittanceLine, BigDecimal>()
        command.unpaid.forEachIndexed { index, entry ->
            val line =
                lineOf(entry)?.takeIf {
                    isPartOf(it, entry.amount ?: it.amount, cycle.currencyCode)
                }
            if (line == null || unpaid.put(line, entry.amount ?: line.amount) != null) {
                invalid(
                    PaymentErrors.REMITTANCE_UNPAID_INVALID,
                    "An unpaid person is one of the file, named once and in one way, for at most " +
                        "what it says.",
                    field = "unpaid[$index]",
                )
            }
        }
        payable
            .filter { it.variance in command.unpaidVariances }
            .forEach { unpaid.putIfAbsent(it, it.amount) }
        return unpaid
    }

    /**
     * Finds the line an entry names. A payroll number is looked up in the file itself, never in the
     * register: it may have been given to somebody else since the file was read.
     */
    private fun finder(
        cycle: CheckoffCycle,
        remittance: CheckoffRemittance,
        payable: List<CheckoffRemittanceLine>,
        stated: List<UnpaidLine>,
    ): (UnpaidLine) -> CheckoffRemittanceLine? {
        val byId = payable.associateBy { it.id }
        if (stated.all { it.payrollNumber == null }) return { byId[it.lineId] }
        val byLineNumber = payable.filter { it.lineNumber != null }.associateBy { it.lineNumber }
        // A line stands for all the rows of its payroll number, under the number of the first.
        val firstRows =
            files
                .read(remittance, cycle.currencyCode)
                .lines
                .distinctBy { it.payrollNumber }
                .associate { it.payrollNumber to it.line }
        return { entry ->
            val number = entry.payrollNumber?.let(PayrollNumbers::asRegistered)
            when {
                number == null -> byId[entry.lineId]
                entry.lineId != null -> null
                else -> firstRows[number]?.let(byLineNumber::get)
            }
        }
    }

    private fun isPartOf(
        line: CheckoffRemittanceLine,
        amount: BigDecimal,
        currencyCode: String,
    ): Boolean =
        amount.signum() > 0 &&
            amount <= line.amount &&
            PaymentAmounts.fits(amount, currencyCode)
}
