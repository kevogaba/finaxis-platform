package com.finaxis.platform.lifecycle.adapter.inbound.web.dto

import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.time.OffsetDateTime
import java.util.UUID

private const val MAX_REASON_LENGTH = 500
private const val MAX_KIND_LENGTH = 100

/** A background job whose retries have ended. */
@Schema(description = "A background job whose retries have ended. Carries none of its data.")
data class FailedJobResponse(
    val id: UUID,
    @field:Schema(description = "What the job does", example = "KeycloakUserProvisioning")
    val kind: String,
    @field:Schema(
        description = "The failure code, or the exception's class name",
        example = "IDENTITY_PROVIDER_FAILED:UNAVAILABLE",
    )
    val failure: String,
    val failedAt: OffsetDateTime,
    @field:Schema(description = "How many times it ran and failed", example = "21")
    val failures: Int,
)

/** Why one failed job is run again. */
data class RerunFailedJobRequest(
    @field:NotBlank
    @field:Size(max = MAX_REASON_LENGTH)
    @field:Schema(description = "Why, recorded in the audit row")
    val reason: String?,
)

/** Why every failed job of one kind is run again. */
data class RerunFailedJobsRequest(
    @field:NotBlank
    @field:Size(max = MAX_KIND_LENGTH)
    @field:Schema(description = "The `kind` of a listed job", example = "KeycloakUserProvisioning")
    val kind: String?,
    @field:NotBlank
    @field:Size(max = MAX_REASON_LENGTH)
    @field:Schema(description = "Why, recorded in the audit row")
    val reason: String?,
)

/** What running every failed job of one kind again did. */
data class RerunFailedJobsResponse(
    @field:Schema(description = "The jobs queued again")
    val requeued: Int,
    @field:Schema(description = "Whether the limit of one call was reached: call again")
    val more: Boolean,
)
