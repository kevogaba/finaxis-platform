package com.finaxis.platform.payments.adapter.inbound.outbox

import com.finaxis.platform.common.jobs.deterministicJobId
import com.finaxis.platform.common.transitions.OutboxHandlerHints
import com.finaxis.platform.payments.adapter.inbound.jobrunr.MatchStatementJobRequest
import com.finaxis.platform.payments.adapter.inbound.jobrunr.ReadStatementJobRequest
import com.finaxis.platform.payments.domain.StatementMatchingRequested
import com.finaxis.platform.payments.domain.StatementUploaded
import io.namastack.outbox.annotation.OutboxHandler
import org.jobrunr.scheduling.JobRequestScheduler
import org.springframework.context.annotation.ImportRuntimeHints
import org.springframework.stereotype.Component

/** What happens after a statement file is uploaded, and after it was read. */
@Component
@ImportRuntimeHints(StatementOutboxHints::class)
class StatementOutboxHandlers(
    private val jobs: JobRequestScheduler,
) {
    /** Queues the reading: one job for each import. */
    @OutboxHandler(id = "payments.read-statement")
    fun read(event: StatementUploaded) {
        jobs.enqueue(
            deterministicJobId("statement-read:${event.statementImportId}"),
            ReadStatementJobRequest(event.organisationId, event.statementImportId),
        )
    }

    /** Queues the matching of its lines: one job for each request. */
    @OutboxHandler(id = "payments.match-statement")
    fun match(event: StatementMatchingRequested) {
        jobs.enqueue(
            deterministicJobId("statement-match:${event.statementImportId}:${event.version}"),
            MatchStatementJobRequest(event.organisationId, event.statementImportId),
        )
    }
}

/** The native image's metadata for [StatementOutboxHandlers] and the event they take. */
class StatementOutboxHints : OutboxHandlerHints(StatementOutboxHandlers::class.java)
