package com.finaxis.platform.payments.application.reconciliation

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.payments.PaymentTenantLookup
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.actingFor
import com.finaxis.platform.payments.application.query.ActorOnRecord
import com.finaxis.platform.payments.application.settlement.SettlementAccountStore
import com.finaxis.platform.payments.application.statement.StatementImport
import com.finaxis.platform.payments.application.statement.StatementStore
import com.finaxis.platform.payments.domain.StatementImportStatus
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * Matches the lines of a statement with the books (#579, ADR 0067 M9, M13), in the background and
 * in the name of whoever uploaded it. It checks no permission: the job an upload or a person's
 * request queued, and the nightly run, are its only callers.
 *
 * Each line is one posting transaction, so a repeat does only what is left and one line never
 * undoes another. Nothing is matched while the business day is closed: the lines then wait for the
 * next run.
 */
@Service
@Suppress("LongParameterList") // The stores of a run and the two halves of it.
class StatementMatching(
    private val transactions: PostingTransactions,
    private val statements: StatementStore,
    private val accounts: SettlementAccountStore,
    private val tenants: PaymentTenantLookup,
    private val lines: StatementLineMatches,
    private val matching: StatementLineMatching,
    private val keeping: ReconciliationKeeping,
) {
    /** Matches what waits in the statement and then compares it with the books. */
    fun run(
        organisationId: UUID,
        importId: UUID,
    ) {
        val import = statements.find(organisationId, importId) ?: return
        if (import.status != StatementImportStatus.PARSED) return
        val today = tenants.currentBusinessDate(organisationId) ?: return
        val account = checkNotNull(accounts.find(organisationId, import.settlementAccountId))
        val run =
            MatchingRun(
                account = account,
                today = today,
                actor = ActorOnRecord.of(checkNotNull(import.uploadedBy), organisationId),
                from = lines.countedFrom(organisationId, account.id),
            )
        actingFor(organisationId, run.actor.actorId, account.branchId) {
            if (lines.waiting(import).all { matchedOrLeft(run, it) }) compare(run, import)
        }
    }

    /**
     * Matches one line; false when the business day is not open, which ends the run. A product or
     * a permission may refuse the member's money, which then waits in suspense, and a line that is
     * refused even so is left for the next run.
     */
    private fun matchedOrLeft(
        run: MatchingRun,
        lineId: UUID,
    ): Boolean {
        val refused = attempt(run, lineId, credit = true)
        if (refused == null || refused.code == PaymentErrors.DAY_NOT_OPEN) return refused == null
        val left = attempt(run, lineId, credit = false) ?: return true
        logger.warn(
            "payments.statement_line_left organisation={} line={} code={}",
            run.actor.organisationId,
            lineId,
            left.code,
        )
        return left.code != PaymentErrors.DAY_NOT_OPEN
    }

    /** What refused the line, or null when nothing did. */
    private fun attempt(
        run: MatchingRun,
        lineId: UUID,
        credit: Boolean,
    ): ApplicationException? =
        try {
            transactions.run("Matching a statement line") { matching.match(run, lineId, credit) }
            null
        } catch (ex: ApplicationException) {
            // Not a refusal: the same line may pass on the job's next try.
            if (ex.code == PostingErrorCodes.POSTING_RETRIES_EXHAUSTED) throw ex
            ex
        }

    private fun compare(
        run: MatchingRun,
        import: StatementImport,
    ) = transactions.run("Comparing a statement with the books") {
        keeping.compare(run.account, import, run.today)
    }

    private companion object {
        val logger: Logger = LoggerFactory.getLogger(StatementMatching::class.java)
    }
}
