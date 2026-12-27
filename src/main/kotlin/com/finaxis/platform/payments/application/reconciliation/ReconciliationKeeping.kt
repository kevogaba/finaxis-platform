package com.finaxis.platform.payments.application.reconciliation

import com.finaxis.platform.accounting.LedgerAccountBalances
import com.finaxis.platform.payments.PaymentDeadlines
import com.finaxis.platform.payments.application.settlement.SettlementAccount
import com.finaxis.platform.payments.application.settlement.SettlementAccountStore
import com.finaxis.platform.payments.application.statement.StatementImport
import com.finaxis.platform.payments.domain.ReconciliationReason
import com.finaxis.platform.payments.domain.ReconciliationResolution
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * Opens the exceptions that comparing a statement with the books brings up, and settles those that
 * what was missing has overtaken (#579, ADR 0067 M13). It checks no permission.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class ReconciliationKeeping(
    private val exceptions: ReconciliationStore,
    private val comparison: StatementComparison,
    private val lines: StatementLineMatches,
    private val accounts: SettlementAccountStore,
    private val balances: LedgerAccountBalances,
    private val deadlines: PaymentDeadlines,
) {
    /** Opens an exception about [subject] today, with the deadlines of the account's branch. */
    fun open(
        account: SettlementAccount,
        subject: ExceptionSubject,
        today: LocalDate,
    ) = exceptions.open(
        account.organisationId,
        subject,
        today,
        deadlines.of(account.organisationId, account.branchId, today),
    )

    /**
     * Compares the books of [account] with [import], once its lines were matched: what the
     * statement should have shown, and what it says the account holds.
     */
    fun compare(
        account: SettlementAccount,
        import: StatementImport,
        today: LocalDate,
    ) {
        val organisation = account.organisationId
        settleOvertaken(organisation)
        // The last day of a statement may still go on at the bank, so it waits for the next one.
        comparison
            .unshown(account, lines.countedFrom(organisation, account.id), import.period.to)
            .forEach {
                open(
                    account,
                    ExceptionSubject(
                        reason = ReconciliationReason.NOT_ON_STATEMENT,
                        settlementAccountId = account.id,
                        record = it,
                    ),
                    today,
                )
            }
        compareBalance(account, today)
        comparison.concludeIfDone(import)
    }

    /** Settles, in nobody's name, what was shown, arrived or undone since it was opened. */
    fun settleOvertaken(organisationId: UUID) =
        exceptions.overtaken(organisationId).forEach { (exception, how) ->
            exceptions
                .find(organisationId, exception.id, forUpdate = true)
                ?.takeIf { it.settlement == null }
                ?.let { exceptions.settle(it, ExceptionSettlement(resolution = how, by = null)) }
        }

    /** What nobody sees from a statement: transfers under way too long, and open differences. */
    fun review(
        organisationId: UUID,
        today: LocalDate,
    ) {
        settleOvertaken(organisationId)
        comparison.overdueTransfers(organisationId, today).forEach {
            open(account(organisationId, it.settlementAccountId), it, today)
        }
        exceptions.accountsThatDiffer(organisationId).forEach {
            compareBalance(account(organisationId, it), today)
        }
    }

    /** Opens, or settles, the one exception that the books and the newest statement differ. */
    private fun compareBalance(
        account: SettlementAccount,
        today: LocalDate,
    ) {
        val organisation = account.organisationId
        val stated = comparison.newestBalance(organisation, account.id) ?: return
        val held = balances.current(organisation, account.ledger.glAccountId) ?: return
        val from = lines.countedFrom(organisation, account.id)
        val expected =
            stated.closingBalance + comparison.knownDifference(account, from, stated.asOf)
        if (held.compareTo(expected) == 0) {
            exceptions.openBalanceException(organisation, account.id)?.let {
                exceptions.settle(
                    it,
                    ExceptionSettlement(ReconciliationResolution.MATCHED, by = null),
                )
            }
        } else if (!stated.accepted) {
            open(
                account,
                ExceptionSubject(
                    reason = ReconciliationReason.BALANCE_DIFFERS,
                    settlementAccountId = account.id,
                    importId = stated.importId,
                ),
                today,
            )
        }
    }

    private fun account(
        organisationId: UUID,
        id: UUID,
    ): SettlementAccount = checkNotNull(accounts.find(organisationId, id)) { "Unknown account." }
}
