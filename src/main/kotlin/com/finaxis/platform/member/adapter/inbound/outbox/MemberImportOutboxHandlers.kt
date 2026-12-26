package com.finaxis.platform.member.adapter.inbound.outbox

import com.finaxis.platform.common.jobs.deterministicJobId
import com.finaxis.platform.common.transitions.OutboxHandlerHints
import com.finaxis.platform.member.adapter.inbound.jobrunr.ApplyMemberImportJobRequest
import com.finaxis.platform.member.adapter.inbound.jobrunr.ValidateMemberImportJobRequest
import com.finaxis.platform.member.domain.MemberImportApproved
import com.finaxis.platform.member.domain.MemberImportUploaded
import io.namastack.outbox.annotation.OutboxHandler
import org.jobrunr.scheduling.JobRequestScheduler
import org.springframework.context.annotation.ImportRuntimeHints
import org.springframework.stereotype.Component

/** What happens after an import file is uploaded, and after its batch is approved. */
@Component
@ImportRuntimeHints(MemberImportOutboxHints::class)
class MemberImportOutboxHandlers(
    private val jobs: JobRequestScheduler,
) {
    /** Queues the dry run: one job for each batch. */
    @OutboxHandler(id = "member.validate-import")
    fun validate(event: MemberImportUploaded) {
        jobs.enqueue(
            deterministicJobId("member-import-validate:${event.batchId}"),
            ValidateMemberImportJobRequest(event.organisationId, event.batchId),
        )
    }

    /** Queues the apply: one job for each batch. */
    @OutboxHandler(id = "member.apply-import")
    fun apply(event: MemberImportApproved) {
        jobs.enqueue(
            deterministicJobId("member-import-apply:${event.batchId}"),
            ApplyMemberImportJobRequest(event.organisationId, event.batchId),
        )
    }
}

/** The native image's metadata for [MemberImportOutboxHandlers] and the events they take. */
class MemberImportOutboxHints : OutboxHandlerHints(MemberImportOutboxHandlers::class.java)
