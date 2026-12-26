package com.finaxis.platform.shares.application.query

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerPosition
import com.finaxis.platform.accounting.SubledgerStatementProvider
import com.finaxis.platform.accounting.application.subledger.SubledgerStatement
import com.finaxis.platform.accounting.application.subledger.SubledgerStatementReader
import com.finaxis.platform.accounting.application.subledger.SubledgerStatementRequest
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.shares.application.account.ShareAccount
import com.finaxis.platform.shares.application.account.ShareLedgerPosting
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** The window and page of a statement; [pageToken] is what the previous page gave. */
data class ShareStatementQuery(
    val from: LocalDate,
    val to: LocalDate,
    val pageToken: String?,
    val pageSize: Int?,
)

/** A page of an account's statement, in the ledger's signs: shares held are negative. */
data class ShareStatementView(
    val account: ShareAccount,
    val statement: SubledgerStatement,
)

/**
 * The statement of one share account (#439). The gate is [ShareAccountQueryService.get]'s, so who
 * sees the account sees its statement; the bounds, the page token and the running balance are
 * accounting's.
 */
@Service
class ShareStatementQueryService(
    private val accounts: ShareAccountQueryService,
    private val statements: SubledgerStatementReader,
    @Qualifier("jooqShareStatements")
    private val movements: SubledgerStatementProvider,
) {
    /** One page of what moved the account in a window, oldest first. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun statement(
        actor: ShareActor,
        accountId: UUID,
        query: ShareStatementQuery,
    ): ShareStatementView {
        val account = accounts.get(actor, accountId).account
        val request =
            SubledgerStatementRequest(
                actorId = actor.actorId,
                position =
                    SubledgerPosition(
                        actor.organisationId,
                        ShareLedgerPosting.SOURCE_MODULE,
                        ControlSubledgerKind.SHARE_CAPITAL,
                        account.accountNumber,
                    ),
                fromDate = query.from,
                toDate = query.to,
                branchId = account.branchId,
                pageToken = query.pageToken,
                pageSize = query.pageSize,
            )
        return ShareStatementView(account, statements.read(movements, request))
    }
}
