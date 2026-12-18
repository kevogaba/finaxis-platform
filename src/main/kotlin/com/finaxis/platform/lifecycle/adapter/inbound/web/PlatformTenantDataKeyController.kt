package com.finaxis.platform.lifecycle.adapter.inbound.web

import com.finaxis.platform.common.datakeys.TenantDataKeyPermissions
import com.finaxis.platform.common.datakeys.TenantDataKeyView
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.DataKeyReasonRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.DataKeyRotationResponse
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.KekRewrapResponse
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.TenantDataKeyResponse
import com.finaxis.platform.lifecycle.application.TenantDataKeyAdministrationService
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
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
import java.util.UUID

/** A tenant's data-key versions, relative to the platform namespace (#505). */
private const val TENANT_DATA_KEYS = "/tenants/{tenant_id}/data-keys"

/**
 * The platform's administration of tenant data keys (#505, ADR 0060 W6): lists a tenant's key
 * versions, rotates the key, destroys a retired version and re-wraps live keys under the current
 * key-encryption key. No route returns key material: a version is named by its number, its status
 * and its key-encryption key reference, and a mutation answers only ids, numbers and counts.
 *
 * The authority is checked at the route and again in [TenantDataKeyAdministrationService], which
 * refuses a caller without the platform permission and the reserved `PLATFORM` organisation.
 */
@RestController
@RequestMapping(ApiPaths.Routes.PLATFORM, version = ApiPaths.VERSION)
@Tag(
    name = "Platform Tenant Data Keys",
    description = "Reserved platform administration of tenant data keys (#505)",
)
@SecurityRequirement(name = "bearer-key")
@Validated
class PlatformTenantDataKeyController(
    private val administration: TenantDataKeyAdministrationService,
) {
    /** Lists one page of a tenant's data-key versions, newest first, with no key material. */
    @GetMapping(TENANT_DATA_KEYS)
    @PreAuthorize("hasAuthority('${TenantDataKeyPermissions.VIEW}')")
    @Operation(
        summary = "List a tenant's data-key versions",
        description =
            "Lists the versions of the tenant's data key, newest first, each with its status, " +
                "its key-encryption key reference and the number of ciphertexts under it. Never " +
                "carries key material. Requires `tenant_data_key.view` in the platform " +
                "organisation.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Data-key version page, newest first"),
        ApiResponse(
            responseCode = "400",
            description = "The page or size is outside its bounds",
        ),
        ApiResponse(responseCode = "404", description = "Tenant not found"),
        ApiResponse(
            responseCode = "409",
            description = "The reserved platform organisation is refused",
        ),
    )
    fun listDataKeys(
        @PathVariable("tenant_id") tenantId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<TenantDataKeyResponse> {
        requireValidPage(page, size)
        val caller = CallerContextResolver.getPlatformCaller()
        val result = administration.list(tenantId, caller, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Rotates the tenant's active data key: the new version is active, the old one retires. */
    @PostMapping("$TENANT_DATA_KEYS/rotate")
    @PreAuthorize("hasAuthority('${TenantDataKeyPermissions.ROTATE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.PLATFORM)
    @Operation(
        summary = "Rotate a tenant's data key",
        description =
            "Creates the tenant's next data-key version and retires the active one to " +
                "DECRYPT_ONLY, and queues a re-key of the tenant's ciphertext to the new " +
                "version. " +
                "Requires `tenant_data_key.rotate` and `tenant_data_key.view` in the platform " +
                "organisation. A person must perform it, with a reason.",
        parameters = [
            Parameter(
                name = "Idempotency-Key",
                description = "Optional UUID; the server generates one when omitted.",
                `in` = ParameterIn.HEADER,
                schema = Schema(type = "string", format = "uuid"),
            ),
        ],
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "403",
            description =
                "Missing permission: `tenant_data_key.rotate`, or its view " +
                    "`tenant_data_key.view`, in the platform organisation",
        ),
        ApiResponse(
            responseCode = "200",
            description = "Rotation: the new version and the retired one",
            content = [Content(schema = Schema(implementation = DataKeyRotationResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "Tenant not found"),
        ApiResponse(
            responseCode = "409",
            description =
                "The reserved platform organisation, a tenant not eligible for a key, a tenant " +
                    "with no active key (`data_keys.no_active_key`), or a key that cannot be " +
                    "wrapped under the configured key-encryption keys (`data_keys.unavailable`)",
        ),
    )
    fun rotateDataKey(
        @PathVariable("tenant_id") tenantId: UUID,
        @RequestBody @Valid request: DataKeyReasonRequest,
    ): DataKeyRotationResponse {
        val caller = CallerContextResolver.getPlatformCaller()
        val rotation =
            administration.rotate(tenantId, caller, checkNotNull(request.reason))
        return DataKeyRotationResponse(
            version = rotation.keyVersion,
            previousVersion = rotation.previousKeyVersion,
        )
    }

    /** Destroys a retired version of the tenant's data key, once no ciphertext remains under it. */
    @PostMapping("$TENANT_DATA_KEYS/{version_number}/destroy")
    @PreAuthorize("hasAuthority('${TenantDataKeyPermissions.ROTATE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.PLATFORM)
    @Operation(
        summary = "Destroy a retired data-key version",
        description =
            "Destroys one DECRYPT_ONLY version: its wrapped key is erased and the version is " +
                "kept " +
                "as DESTROYED. Refused while any stored ciphertext is still encrypted under it. " +
                "Requires `tenant_data_key.rotate` and `tenant_data_key.view` in the platform " +
                "organisation.",
        parameters = [
            Parameter(
                name = "Idempotency-Key",
                description = "Optional UUID; the server generates one when omitted.",
                `in` = ParameterIn.HEADER,
                schema = Schema(type = "string", format = "uuid"),
            ),
        ],
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "403",
            description =
                "Missing permission: `tenant_data_key.rotate`, or its view " +
                    "`tenant_data_key.view`, in the platform organisation",
        ),
        ApiResponse(responseCode = "204", description = "Version destroyed"),
        ApiResponse(
            responseCode = "404",
            description = "Tenant not found, or the tenant holds no such version",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The version is not retired, or ciphertext remains under it " +
                    "(`data_keys.ciphertext_remains`), or the key cannot be unwrapped under the " +
                    "configured key-encryption keys (`data_keys.unavailable`)",
        ),
    )
    fun destroyDataKey(
        @PathVariable("tenant_id") tenantId: UUID,
        @PathVariable("version_number") versionNumber: Int,
        @RequestBody @Valid request: DataKeyReasonRequest,
    ): ResponseEntity<Nothing> {
        val caller = CallerContextResolver.getPlatformCaller()
        administration.destroy(tenantId, versionNumber, caller, checkNotNull(request.reason))
        return ResponseEntity.noContent().build()
    }

    /** Re-wraps one bounded batch of live keys under the current key-encryption key. */
    @PostMapping("/data-keys/kek-rewrap")
    @PreAuthorize("hasAuthority('${TenantDataKeyPermissions.ROTATE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.PLATFORM)
    @Operation(
        summary = "Re-wrap live data keys under the current key-encryption key",
        description =
            "Re-wraps at most the configured batch of live data keys that another " +
                "key-encryption key wraps, under the current one, and answers how many it " +
                "re-wrapped and how many remain; repeat until `remaining` is 0. Requires " +
                "`tenant_data_key.rotate` and `tenant_data_key.view` in the platform organisation.",
        parameters = [
            Parameter(
                name = "Idempotency-Key",
                description = "Optional UUID; the server generates one when omitted.",
                `in` = ParameterIn.HEADER,
                schema = Schema(type = "string", format = "uuid"),
            ),
        ],
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "403",
            description =
                "Missing permission: `tenant_data_key.rotate`, or its view " +
                    "`tenant_data_key.view`, in the platform organisation",
        ),
        ApiResponse(
            responseCode = "200",
            description = "Batch: the number re-wrapped and the number remaining",
            content = [Content(schema = Schema(implementation = KekRewrapResponse::class))],
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "A key cannot be unwrapped or wrapped under the configured key-encryption keys " +
                    "(`data_keys.unavailable`); the batch is rolled back",
        ),
    )
    fun rewrapDataKeys(
        @RequestBody @Valid request: DataKeyReasonRequest,
    ): KekRewrapResponse {
        val caller = CallerContextResolver.getPlatformCaller()
        val result = administration.rewrap(caller, checkNotNull(request.reason))
        return KekRewrapResponse(rewrapped = result.rewrapped, remaining = result.remaining)
    }

    private fun TenantDataKeyView.toResponse() =
        TenantDataKeyResponse(
            version = metadata.keyVersion,
            status = metadata.status.name,
            algorithm = metadata.algorithm,
            kekReference = metadata.kekReference,
            activatedAt = metadata.activatedAt,
            retiredAt = metadata.retiredAt,
            destroyedAt = metadata.destroyedAt,
            ciphertextCount = ciphertextCount,
        )
}
