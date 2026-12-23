package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.jobs.FailedJobPage
import com.finaxis.platform.common.jobs.FailedJobs
import com.finaxis.platform.common.jobs.FailedJobsRerun
import com.finaxis.platform.common.jobs.JobRequeueOutcome
import com.finaxis.platform.lifecycle.PermissionGuard
import com.finaxis.platform.lifecycle.PlatformCaller
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** The permissions of failed background jobs, held in the platform organisation. */
object BackgroundJobPermissions {
    /** Lists failed jobs. */
    const val VIEW = "background_job.view"

    /** Runs failed jobs again. */
    const val RERUN = "background_job.rerun"
}

/**
 * The platform's view of the background jobs whose retries have ended, and the way to run them
 * again once the cause is mended (ADR 0063, decision 13).
 *
 * JobRunr saves a requeued job on a connection of its own, so a failure here cannot take it back.
 * Each request is therefore put on record, in its own transaction, before it touches a job; what
 * it did is recorded after.
 */
@Service
class FailedJobAdministrationService(
    private val permissionGuard: PermissionGuard,
    private val auditService: AuditService,
    private val failedJobs: FailedJobs,
) {
    /** One page of the failed jobs, the latest failure first. */
    @GatedRead
    fun list(
        caller: PlatformCaller,
        page: Int,
        size: Int,
    ): FailedJobPage {
        permissionGuard.requirePlatformPermission(caller.actorId, BackgroundJobPermissions.VIEW)
        return failedJobs.page(page, size)
    }

    /** Runs one failed job again; 409 when it is not failed any more. */
    @Transactional
    fun rerun(
        jobId: UUID,
        caller: PlatformCaller,
        reason: String,
    ) {
        permissionGuard.requirePlatformPermission(caller.actorId, BackgroundJobPermissions.RERUN)
        auditService.recordIndependently(request(caller, reason, jobId = jobId))
        when (failedJobs.rerun(jobId)) {
            JobRequeueOutcome.REQUEUED -> {
                auditService.record(result(caller, reason, requeued = 1, jobId = jobId))
            }

            JobRequeueOutcome.NOT_FAILED -> {
                throw ConflictException(safeDetail = NOT_FAILED)
            }

            JobRequeueOutcome.NOT_FOUND -> {
                throw ResourceNotFoundException()
            }
        }
    }

    /** Runs the failed jobs of one kind again, at most [RERUN_LIMIT] in one call. */
    @Transactional
    fun rerunAll(
        kind: String,
        caller: PlatformCaller,
        reason: String,
    ): FailedJobsRerun {
        permissionGuard.requirePlatformPermission(caller.actorId, BackgroundJobPermissions.RERUN)
        auditService.recordIndependently(request(caller, reason, kind = kind))
        return failedJobs.rerunAll(kind, RERUN_LIMIT).also {
            auditService.record(result(caller, reason, it.requeued, kind = kind))
        }
    }

    private fun request(
        caller: PlatformCaller,
        reason: String,
        jobId: UUID? = null,
        kind: String? = null,
    ) = AuditCommand(
        actorType = "USER",
        actorId = caller.actorId.toString(),
        tenantId = PlatformOrganisation.ID.toString(),
        action = "background_job.rerun_requested",
        resourceType = "BACKGROUND_JOB",
        resourceId = jobId?.toString(),
        outcome = AuditOutcome.SUCCESS,
        severity = AuditSeverity.HIGH,
        reason = reason,
        // The resource column holds UUIDs only, so a bulk re-run names its kind here.
        metadata = kind?.let { mapOf("kind" to it) }.orEmpty(),
    )

    private fun result(
        caller: PlatformCaller,
        reason: String,
        requeued: Int,
        jobId: UUID? = null,
        kind: String? = null,
    ): AuditCommand {
        val request = request(caller, reason, jobId, kind)
        return request.copy(
            action = "background_job.rerun",
            metadata = request.metadata + ("requeued" to requeued),
        )
    }

    private companion object {
        const val RERUN_LIMIT = 1_000
        const val NOT_FAILED = "The job is not failed: it is waiting, running or finished."
    }
}
