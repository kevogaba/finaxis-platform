package com.finaxis.platform.accounting.application.subledger

import com.finaxis.platform.accounting.SubledgerStatementProvider
import com.finaxis.platform.accounting.application.RequiredSnapshotIsolation
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.springframework.stereotype.Component

/**
 * How a product module serves a statement of one of its positions (#439): the assembler, with the
 * platform's cursor seal, page bounds and snapshot rule.
 *
 * It checks no permission. The caller has already decided that the actor of the request may see
 * the position, and calls this in a `REPEATABLE_READ` transaction of its own, which is verified
 * here before anything is read. The module passes its **own** provider, because the general ledger
 * can answer for every class of position too and is to be compared with the module's answer, never
 * put in its place.
 */
@Component
class SubledgerStatementReader(
    private val cursors: SubledgerStatementCursors,
    private val snapshots: SnapshotIsolationGuard,
    private val pagination: PaginationProperties,
) {
    /** One page of the statement [request] asks for, of the platform's default size if unsaid. */
    fun read(
        provider: SubledgerStatementProvider,
        request: SubledgerStatementRequest,
    ): SubledgerStatement {
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "A sub-ledger statement",
        )
        return SubledgerStatementAssembler.statementOf(
            provider = provider,
            cursors = cursors,
            request = request.copy(pageSize = request.pageSize ?: pagination.defaultPageSize),
            maxPageSize = pagination.maxPageSize,
        )
    }
}
