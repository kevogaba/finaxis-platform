package com.finaxis.platform.lending.application.query

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerPosition
import com.finaxis.platform.accounting.SubledgerStatementProvider
import com.finaxis.platform.accounting.application.subledger.SubledgerStatement
import com.finaxis.platform.accounting.application.subledger.SubledgerStatementReader
import com.finaxis.platform.accounting.application.subledger.SubledgerStatementRequest
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanAccountErrors
import com.finaxis.platform.lending.application.accounts.LoanLedgerPosting
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.domain.LoanStatus
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** The window and page of a statement; [pageToken] is what the previous page gave. */
data class LoanStatementQuery(
    val from: LocalDate,
    val to: LocalDate,
    val pageToken: String?,
    val pageSize: Int?,
)

/** A page of what moved the principal of a loan. */
data class LoanStatementView(
    /** The loan as it is now, with what is owed on it. */
    val loan: LoanAccount,
    val statement: SubledgerStatement,
)

/**
 * The statement of one loan's principal (#618, ADR 0069 N17). The gate is
 * [LoanAccountQueryService.get]'s, so who sees the loan sees its statement. The bounds, the page
 * token and the running balance are accounting's.
 */
@Service
class LoanStatementQueryService(
    private val loans: LoanAccountQueryService,
    private val statements: SubledgerStatementReader,
    @Qualifier("loanStatements")
    private val provider: SubledgerStatementProvider,
) {
    /** One page of what moved the principal in a window, oldest first. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun statement(
        actor: LendingActor,
        loanId: UUID,
        query: LoanStatementQuery,
    ): LoanStatementView {
        val loan = loans.get(actor, loanId)
        // Another loan may have its number.
        if (loan.status == LoanStatus.CANCELLED) {
            conflict(LoanAccountErrors.CANCELLED, "A cancelled loan has no statement.")
        }
        val request =
            SubledgerStatementRequest(
                actorId = actor.actorId,
                position =
                    SubledgerPosition(
                        actor.organisationId,
                        LoanLedgerPosting.SOURCE_MODULE,
                        ControlSubledgerKind.LOAN_PRINCIPAL,
                        loan.loanNumber,
                    ),
                fromDate = query.from,
                toDate = query.to,
                branchId = loan.branchId,
                pageToken = query.pageToken,
                pageSize = query.pageSize,
            )
        return LoanStatementView(loan, statements.read(provider, request))
    }
}
