package com.finaxis.platform.deposits.application.query

import com.finaxis.platform.accounting.SubledgerPosition
import com.finaxis.platform.accounting.SubledgerStatementProvider
import com.finaxis.platform.accounting.application.subledger.SubledgerStatement
import com.finaxis.platform.accounting.application.subledger.SubledgerStatementReader
import com.finaxis.platform.accounting.application.subledger.SubledgerStatementRequest
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositLedgerPosting
import com.finaxis.platform.deposits.domain.FamilyPolicy
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** The window and page of a statement; [pageToken] is what the previous page gave. */
data class DepositStatementQuery(
    val from: LocalDate,
    val to: LocalDate,
    val pageToken: String?,
    val pageSize: Int?,
)

/** A page of an account's statement, in the ledger's signs: money held for a member is negative. */
data class DepositStatementView(
    /** The account as it is now, with what is held of it and what it earned. */
    val account: DepositAccount,
    val statement: SubledgerStatement,
)

/**
 * The statement of one deposit account (#594, ADR 0068 D4). The gate is
 * [DepositAccountQueryService.get]'s, so who sees the account sees its statement, and an account
 * of the other family is as unknown here as there. The bounds, the page token and the running
 * balance are accounting's.
 */
@Service
class DepositStatementQueryService(
    private val accounts: DepositAccountQueryService,
    private val statements: SubledgerStatementReader,
    @Qualifier("bosaDepositStatements")
    bosa: SubledgerStatementProvider,
    @Qualifier("savingsDepositStatements")
    savings: SubledgerStatementProvider,
) {
    private val providers = listOf(bosa, savings)

    /** One page of what moved the account in a window, oldest first. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun statement(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        query: DepositStatementQuery,
    ): DepositStatementView {
        val account = accounts.get(actor, policy, accountId).account
        val request =
            SubledgerStatementRequest(
                actorId = actor.actorId,
                position =
                    SubledgerPosition(
                        actor.organisationId,
                        DepositLedgerPosting.SOURCE_MODULE,
                        policy.controlKind,
                        account.accountNumber,
                    ),
                fromDate = query.from,
                toDate = query.to,
                branchId = account.branchId,
                pageToken = query.pageToken,
                pageSize = query.pageSize,
            )
        val provider = providers.single { it.supports(policy.controlKind) }
        return DepositStatementView(account, statements.read(provider, request))
    }
}
