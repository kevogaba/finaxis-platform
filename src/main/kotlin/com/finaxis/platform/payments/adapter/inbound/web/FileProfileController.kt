package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.CreateFileProfileRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.FileProfileResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.toNewProfile
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.application.profile.FileProfileService
import com.finaxis.platform.payments.domain.FileKind
import com.finaxis.platform.payments.domain.FileProfileStatus
import com.finaxis.platform.payments.domain.PaymentPermissions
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
import org.springframework.http.HttpStatus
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

/**
 * How the files of the tenant's banks, providers and employers are laid out (#568, ADR 0067 M9).
 * The reads carry no `@PreAuthorize`: the `@GatedRead` service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.PAYMENT_FILE_PROFILES, version = ApiPaths.VERSION)
@Tag(name = "Payment file profiles", description = "The layouts of payment files (#568)")
@SecurityRequirement(name = "bearer-key")
@Validated
class FileProfileController(
    private val profiles: FileProfileService,
) {
    /** Lists the tenant's file profiles by code. */
    @GetMapping
    @Operation(
        summary = "List payment file profiles",
        description =
            "Lists the tenant's file profiles by code, of one kind and status when given. " +
                "Requires `settlement_account.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "File profile page"),
        ApiResponse(responseCode = "400", description = "A page, size or filter is not valid"),
    )
    fun list(
        @RequestParam(required = false) kind: FileKind?,
        @RequestParam(required = false) status: FileProfileStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<FileProfileResponse> {
        val result = profiles.list(PaymentCaller.tenant(), kind, status, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one file profile. */
    @GetMapping("/{file_profile_id}")
    @Operation(
        summary = "Read a payment file profile",
        description = "Returns one file profile. Requires `settlement_account.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The file profile"),
        ApiResponse(
            responseCode = "404",
            description = "No file profile has this id in the tenant",
        ),
    )
    fun get(
        @PathVariable("file_profile_id") profileId: UUID,
    ): FileProfileResponse = profiles.get(PaymentCaller.tenant(), profileId).toResponse()

    /** Creates a file profile, which never changes afterwards. */
    @PostMapping
    @PreAuthorize("hasAuthority('${PaymentPermissions.PROFILE_MANAGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Create a payment file profile",
        description =
            "Creates the layout of one kind of file. A CSV profile states its columns; CAMT_053 " +
                "and MT940 are for statements and state none. A new layout is a new profile. " +
                "Requires `file_profile.manage`.",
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
            responseCode = "201",
            description = "File profile created",
            content = [Content(schema = Schema(implementation = FileProfileResponse::class))],
        ),
        ApiResponse(responseCode = "409", description = "A file profile has this code"),
        ApiResponse(
            responseCode = "422",
            description = "The code, name or layout is not admissible; the detail says what",
        ),
    )
    fun create(
        @RequestBody @Valid request: CreateFileProfileRequest,
    ): ResponseEntity<FileProfileResponse> =
        ResponseEntity
            .status(HttpStatus.CREATED)
            .body(profiles.create(PaymentCaller.tenant(), request.toNewProfile()).toResponse())

    /** Retires a file profile. */
    @PostMapping("/{file_profile_id}/retire")
    @PreAuthorize("hasAuthority('${PaymentPermissions.PROFILE_MANAGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Retire a payment file profile",
        description =
            "Retires an ACTIVE profile that no pending or approved settlement account uses. It " +
                "cannot be chosen again. Requires `file_profile.manage`.",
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
            responseCode = "200",
            description = "The file profile",
            content = [Content(schema = Schema(implementation = FileProfileResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No file profile has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The profile is already retired, or in use",
        ),
    )
    fun retire(
        @PathVariable("file_profile_id") profileId: UUID,
    ): FileProfileResponse = profiles.retire(PaymentCaller.tenant(), profileId).toResponse()
}
