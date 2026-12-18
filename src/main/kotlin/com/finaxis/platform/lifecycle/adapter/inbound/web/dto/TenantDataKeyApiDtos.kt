package com.finaxis.platform.lifecycle.adapter.inbound.web.dto

import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.time.OffsetDateTime

/**
 * The longest reason a data-key operation takes, in UTF-16 units. The service counts code points
 * again, so a reason of supplementary characters is refused here before it is counted.
 */
private const val MAX_REASON_LENGTH = 500

/**
 * One version of a tenant's data key, as the platform lists it. It names the version, its status
 * and the key-encryption key reference, never the wrapped or the plaintext key material.
 */
@Schema(description = "One version of a tenant's data key. Carries no key material.")
data class TenantDataKeyResponse(
    @field:Schema(description = "The version number, from 1 upward", example = "1")
    val version: Int,
    @field:Schema(description = "ACTIVE, DECRYPT_ONLY or DESTROYED", example = "ACTIVE")
    val status: String,
    @field:Schema(
        description = "The algorithm the version was created for",
        example = "AES-256-GCM",
    )
    val algorithm: String,
    @field:Schema(
        description = "The configured key-encryption key that wraps it",
        example = "config:local1",
    )
    val kekReference: String,
    @field:Schema(description = "When the version became ACTIVE")
    val activatedAt: OffsetDateTime,
    @field:Schema(description = "When the version was retired to DECRYPT_ONLY, or null")
    val retiredAt: OffsetDateTime?,
    @field:Schema(description = "When the version's material was destroyed, or null")
    val destroyedAt: OffsetDateTime?,
    @field:Schema(
        description = "The number of stored ciphertexts still encrypted under this version",
    )
    val ciphertextCount: Long,
)

/**
 * The reason a data-key operation records. Required, not blank, and at most
 * [MAX_REASON_LENGTH] characters: the bound is checked here before the service runs, and the
 * service checks the code points again.
 */
data class DataKeyReasonRequest(
    @field:NotBlank
    @field:Size(max = MAX_REASON_LENGTH)
    @field:Schema(description = "Why the operation is performed, recorded in the audit row")
    val reason: String?,
)

/** The outcome of a tenant data-key rotation: the new version and the one it retired. */
data class DataKeyRotationResponse(
    @field:Schema(description = "The version the rotation created, now ACTIVE")
    val version: Int,
    @field:Schema(description = "The version the rotation retired to DECRYPT_ONLY")
    val previousVersion: Int,
)

/** The outcome of one bounded key-encryption-key re-wrap batch. */
data class KekRewrapResponse(
    @field:Schema(description = "The number of live keys re-wrapped by this call")
    val rewrapped: Int,
    @field:Schema(description = "The live keys still wrapped by another key-encryption key")
    val remaining: Long,
)
