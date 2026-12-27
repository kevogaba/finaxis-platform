package com.finaxis.platform.payments.application.dayend

import com.finaxis.platform.accounting.LedgerAccountBalances
import com.finaxis.platform.common.dayend.DayEndCheck
import com.finaxis.platform.common.dayend.DayEndChecks
import com.finaxis.platform.payments.TillReadiness
import com.finaxis.platform.payments.domain.FloatPosition
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What is undecided or late in payments when a business day ends. */
data class PaymentsOpen(
    /** Cash movements that wait for a second person. */
    val pendingTransfers: Long,
    /** Payment files that wait for a second person. */
    val pendingBatches: Long,
    /** Employers' payments whose members are still being credited. */
    val creditingRemittances: Long,
    /** Settlement accounts whose statement up to the day is missing and not explained. */
    val statementsDue: Long,
    /** Unidentified money past its last day and not explained. */
    val overdueSuspense: Long,
    /** Exceptions past their last day and not explained. */
    val overdueExceptions: Long,
)

/** The account money passes through when it is received, and what may still wait in it. */
data class ReceiptsClearing(
    val glAccountId: UUID,
    /** Uncleared cheques, and employers' payments not yet shared out. */
    val waiting: BigDecimal,
)

/** A float or bank account with limits. */
data class LimitedAccount(
    val glAccountId: UUID,
    val minimum: BigDecimal?,
    val maximum: BigDecimal?,
)

/** Reads what the end of a day depends on (#582); it takes no lock. */
interface PaymentsDayEndReader {
    /** Counts what is open at the end of [businessDate]. */
    fun open(
        organisationId: UUID,
        businessDate: LocalDate,
    ): PaymentsOpen

    /** The receipts clearing account, or null when the tenant has none. */
    fun receiptsClearing(organisationId: UUID): ReceiptsClearing?

    /** The settlement accounts in use that have a limit. */
    fun limitedAccounts(organisationId: UUID): List<LimitedAccount>
}

/**
 * The payments checks of the end of a business day (#582, ADR 0067 M14). A society that has no
 * till, settlement account or check-off passes them all.
 *
 * What can make a blocking one fail holds the open day: an act at a till, a receipt, a cheque, a
 * payout, a transfer, a remittance, money put in suspense, an exception (opened by a statement's
 * match) and turning on the statements of an account.
 */
@Component
class PaymentsDayEndChecks(
    private val tills: TillReadiness,
    private val reader: PaymentsDayEndReader,
    private val balances: LedgerAccountBalances,
) : DayEndChecks {
    override fun of(
        organisationId: UUID,
        businessDate: LocalDate,
    ): List<DayEndCheck> =
        atTheTills(organisationId) +
            decided(reader.open(organisationId, businessDate)) +
            clearing(organisationId) +
            floats(organisationId)

    private fun atTheTills(organisationId: UUID): List<DayEndCheck> {
        val tills = tills.unsettled(organisationId)
        return listOf(
            blocking("tills_closed", tills.openTills.toLong(), "Tills still open."),
            blocking("vaults_closed", tills.openVaults.toLong(), "Vaults still open."),
            blocking(
                "till_variances_decided",
                tills.pendingVariances.toLong(),
                "Cash differences that wait for an approval.",
            ),
            blocking(
                "till_cash_returned",
                tills.unattendedCash.toLong(),
                "Closed tills that still hold cash, which belongs in the vault.",
            ),
        )
    }

    private fun decided(open: PaymentsOpen) =
        listOf(
            blocking(
                "cash_transfers_decided",
                open.pendingTransfers,
                "Cash transfers that wait for an approval.",
            ),
            blocking(
                "payout_batches_decided",
                open.pendingBatches,
                "Payment files that wait for an approval.",
            ),
            blocking(
                "checkoff_credited",
                open.creditingRemittances,
                "Employers' payments whose members are still being credited.",
            ),
            blocking(
                "statements_imported",
                open.statementsDue,
                "Accounts whose statement is missing. Import it, or carry it forward.",
            ),
            blocking(
                "suspense_resolved",
                open.overdueSuspense,
                "Unidentified money past its last day. Resolve it, or carry it forward with a " +
                    "reason.",
            ),
            blocking(
                "reconciliation_resolved",
                open.overdueExceptions,
                "Statement differences past their last day. Settle them, or carry them forward " +
                    "with a reason.",
            ),
        )

    /** The balance is debit positive, and money that waits is a credit. */
    private fun clearing(organisationId: UUID): DayEndCheck {
        val clears =
            reader.receiptsClearing(organisationId)?.let { clearing ->
                val balance = balances.current(organisationId, clearing.glAccountId)
                balance == null || balance.negate().compareTo(clearing.waiting) == 0
            } ?: true
        return blocking(
            "receipts_cleared",
            if (clears) 0 else 1,
            "The receipts clearing account holds more or less than its uncleared cheques and " +
                "the employers' payments still being shared out.",
        )
    }

    private fun floats(organisationId: UUID): DayEndCheck {
        val outside =
            reader.limitedAccounts(organisationId).count { account ->
                val balance =
                    balances.current(organisationId, account.glAccountId) ?: BigDecimal.ZERO
                FloatPosition.of(balance, account.minimum, account.maximum) != FloatPosition.WITHIN
            }
        return DayEndCheck(
            code = "floats_within_limits",
            blocking = false,
            open = outside.toLong(),
            detail = "Accounts whose balance is outside its limits.",
        )
    }

    private fun blocking(
        code: String,
        open: Long,
        detail: String,
    ) = DayEndCheck(code = code, blocking = true, open = open, detail = detail)
}
