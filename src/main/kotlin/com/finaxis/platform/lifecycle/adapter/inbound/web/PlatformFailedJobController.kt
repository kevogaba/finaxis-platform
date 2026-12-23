package com.finaxis.platform.lifecycle.adapter.inbound.web

import com.finaxis.platform.common.jobs.FailedJob
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.FailedJobResponse
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.RerunFailedJobRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.RerunFailedJobsRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.RerunFailedJobsResponse
import com.finaxis.platform.lifecycle.application.BackgroundJobPermissions
import com.finaxis.platform.lifecycle.application.FailedJobAdministrationService
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.ZoneOffset
import java.util.UUID

/** The background jobs whose retries have ended, for the platform's operators (ADR 0063, D13). */
@RestController
@RequestMapping(ApiPaths.Routes.PLATFORM_FAILED_JOBS, version = ApiPaths.VERSION)
@Tag(
    name = "Platform Failed Jobs",
    description = "Background jobs that need a person, across all tenants",
)
@SecurityRequirement(name = "bearer-key")
@Validated
class PlatformFailedJobController(
    private val administration: FailedJobAdministrationService,
) {
    /** Lists one page of failed jobs, the latest failure first. */
    @GetMapping
    @PreAuthorize("hasAuthority('${BackgroundJobPermissions.VIEW}')")
    @Operation(
        summary = "List failed background jobs",
        description =
            "Lists the jobs whose retries have ended, across all tenants, the latest failure " +
                "first. Requires `background_job.view` in the platform organisation.",
    )
    fun list(
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<FailedJobResponse> {
        requireValidPage(page, size)
        val found = administration.list(CallerContextResolver.getPlatformCaller(), page, size)
        return apiPageOf(
            items = found.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = found.totalItems,
        )
    }

    /** Runs one failed job again. */
    @PostMapping("/{job_id}/rerun")
    @PreAuthorize("hasAuthority('${BackgroundJobPermissions.RERUN}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.PLATFORM)
    @Operation(
        summary = "Run a failed job again",
        description =
            "Queues the job again under its own id, with all its retries. Requires " +
                "`background_job.rerun` and `background_job.view` in the platform organisation.",
    )
    @ApiResponse(responseCode = "202", description = "Queued again")
    @ApiResponse(
        responseCode = "409",
        description = "The job is not failed: it is waiting, running or finished",
    )
    fun rerun(
        @PathVariable("job_id") jobId: UUID,
        @RequestBody @Valid request: RerunFailedJobRequest,
    ): ResponseEntity<Nothing> {
        val caller = CallerContextResolver.getPlatformCaller()
        administration.rerun(jobId, caller, checkNotNull(request.reason))
        return ResponseEntity.accepted().build()
    }

    /** Runs the failed jobs of one kind again, after an outage. */
    @PostMapping("/rerun")
    @PreAuthorize("hasAuthority('${BackgroundJobPermissions.RERUN}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.PLATFORM)
    @Operation(
        summary = "Run every failed job of one kind again",
        description =
            "Queues at most 1,000 failed jobs of the kind again, the latest failure first; " +
                "repeat while `more` is true. Requires `background_job.rerun` and " +
                "`background_job.view` in the platform organisation.",
    )
    fun rerunAll(
        @RequestBody @Valid request: RerunFailedJobsRequest,
    ): RerunFailedJobsResponse {
        val caller = CallerContextResolver.getPlatformCaller()
        val result =
            administration.rerunAll(
                checkNotNull(request.kind),
                caller,
                checkNotNull(request.reason),
            )
        return RerunFailedJobsResponse(result.requeued, result.more)
    }

    private fun FailedJob.toResponse() =
        FailedJobResponse(
            id = id,
            kind = kind,
            failure = failure,
            failedAt = failedAt.atOffset(ZoneOffset.UTC),
            failures = failures,
        )
}
