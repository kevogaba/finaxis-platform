package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.AccountMappingReasonRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.AccountMappingResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.AccountMappingSetResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.AmendAccountMappingSetRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.CreateAccountMappingSetRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.RecordVersionRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.accounts
import com.finaxis.platform.accounting.adapter.inbound.web.dto.blankToNull
import com.finaxis.platform.accounting.adapter.inbound.web.dto.people
import com.finaxis.platform.accounting.adapter.inbound.web.dto.personIds
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toMappings
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toPatch
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.application.Patch
import com.finaxis.platform.accounting.application.RecordActorQueryService
import com.finaxis.platform.accounting.application.RecordReferenceQueryService
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetDecisionCommand
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetQueryService
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetService
import com.finaxis.platform.accounting.application.mapping.AccountMappingsQuery
import com.finaxis.platform.accounting.application.mapping.AmendAccountMappingSetCommand
import com.finaxis.platform.accounting.application.mapping.CreateAccountMappingSetCommand
import com.finaxis.platform.accounting.application.mapping.ListAccountMappingSetsQuery
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.domain.AccountMappingSetStatus
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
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
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.net.URI
import java.util.UUID

/**
 * REST controller for account-role mapping sets (#518, ADR 0061 D2): the named, approved map from
 * each account role to one GL account that a posting names to resolve its rule's roles.
 *
 * The caller is the ambient accounting context, never the body. Each mutation is a SERIALIZABLE
 * idempotent route whose service joins the transaction the accounting boundary opened. The
 * services check the permission codes and the second-person rules; the `@PreAuthorize` here is
 * the act's own permission, the coarse gate only.
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_ACCOUNT_MAPPING_SETS, version = ApiPaths.VERSION)
@Tag(name = "Account mapping sets", description = "Account-role mapping set APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
// Required endpoint-level OpenAPI response documentation is intentionally colocated.
@Suppress("LargeClass")
class AccountMappingSetController(
    private val contexts: AccountingContextLookup,
    private val sets: AccountMappingSetService,
    private val queries: AccountMappingSetQueryService,
    private val actors: RecordActorQueryService,
    private val references: RecordReferenceQueryService,
) {
    /** Lists the tenant's account mapping sets. */
    @GetMapping
    @PreAuthorize("hasAuthority('account_mapping.view')")
    @Operation(
        summary = "List account mapping sets",
        description =
            "The tenant's mapping sets in code order, one offset page at a time (`page` from 0, " +
                "`size`), optionally only those in one `status`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Mapping set page"),
        ApiResponse(responseCode = "400", description = "Invalid status, page or size"),
    )
    fun list(
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
        @RequestParam(required = false) status: AccountMappingSetStatus?,
    ): ApiPage<AccountMappingSetResponse> {
        val context = contexts.requireTenantContext()
        val result =
            queries.list(
                ListAccountMappingSetsQuery(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    status = status,
                    page = page,
                    pageSize = size,
                ),
            )
        val people =
            actors.people(
                context,
                AccountingPermissions.ACCOUNT_MAPPING_VIEW,
                result.items.flatMap { it.personIds() },
            )
        return apiPageOf(
            result.items.map { it.toResponse(people) },
            result.page,
            result.pageSize,
            result.totalItems,
        )
    }

    /** Reads one account mapping set. */
    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('account_mapping.view')")
    @Operation(summary = "Get account mapping set", description = "Reads one mapping set.")
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Mapping set",
            content = [Content(schema = Schema(implementation = AccountMappingSetResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "Mapping set not found in the tenant"),
    )
    fun get(
        @PathVariable id: UUID,
    ): AccountMappingSetResponse {
        val context = contexts.requireTenantContext()
        val record = queries.get(context.organisationId, id, context.actorId)
        return record.toResponse(
            actors.people(context, AccountingPermissions.ACCOUNT_MAPPING_VIEW, record.personIds()),
        )
    }

    /** Lists the mappings of one account mapping set, in role order. */
    @GetMapping("/{id}/mappings")
    @PreAuthorize("hasAuthority('account_mapping.view')")
    @Operation(
        summary = "List account mapping set mappings",
        description =
            "The role-to-account mappings of one set, in role order, one offset page at a time.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Mapping page"),
        ApiResponse(responseCode = "404", description = "Mapping set not found in the tenant"),
    )
    fun mappings(
        @PathVariable id: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
    ): ApiPage<AccountMappingResponse> {
        val context = contexts.requireTenantContext()
        val result =
            queries.mappings(
                AccountMappingsQuery(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    setId = id,
                    page = page,
                    pageSize = size,
                ),
            )
        val accounts =
            references.accounts(
                context,
                AccountingPermissions.ACCOUNT_MAPPING_VIEW,
                result.items.map { it.glAccountId },
            )
        return apiPageOf(
            result.items.map { it.toResponse(accounts) },
            result.page,
            result.pageSize,
            result.totalItems,
        )
    }

    /** Proposes an account mapping set. */
    @PostMapping
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('account_mapping.propose')")
    @Operation(
        summary = "Propose an account mapping set",
        description =
            "Creates a `DRAFT` set mapping each account role at most once to a GL account of a " +
                "class the role admits. Only its author may amend or submit it; a second person " +
                "approves it.",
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
            description = "Mapping set proposed",
            content = [Content(schema = Schema(implementation = AccountMappingSetResponse::class))],
        ),
        ApiResponse(responseCode = "409", description = "A live set already has this code"),
        ApiResponse(
            responseCode = "422",
            description = "A role is mapped twice, or an account cannot take its role",
        ),
    )
    fun create(
        @RequestBody @Valid request: CreateAccountMappingSetRequest,
    ): ResponseEntity<AccountMappingSetResponse> {
        val context = contexts.requireTenantContext()
        val created =
            sets.create(
                CreateAccountMappingSetCommand(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    code = requireNotNull(request.code),
                    name = requireNotNull(request.name),
                    description = request.description.blankToNull(),
                    mappings = requireNotNull(request.mappings).toMappings(),
                ),
            )
        return ResponseEntity
            .status(HttpStatus.CREATED)
            .location(URI.create("${ApiPaths.ACCOUNTING_ACCOUNT_MAPPING_SETS}/${created.id}"))
            .body(created.toResponse())
    }

    /** Amends a draft account mapping set. */
    @PatchMapping("/{id}")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('account_mapping.propose')")
    @Operation(
        summary = "Amend an account mapping set",
        description =
            "Amends a `DRAFT` set by its author only. `row_version` is required and must be the " +
                "set's current one, or the amendment is refused as stale. Absent fields are " +
                "unchanged; `mappings` replaces the whole set of mappings; an explicit null " +
                "`description` clears it.",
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
            description = "Mapping set amended",
            content = [Content(schema = Schema(implementation = AccountMappingSetResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "Mapping set not found in the tenant"),
        ApiResponse(
            responseCode = "409",
            description = "Not a draft, or amended since it was read",
        ),
    )
    fun amend(
        @PathVariable id: UUID,
        @RequestBody @Valid request: AmendAccountMappingSetRequest,
    ): AccountMappingSetResponse {
        val context = contexts.requireTenantContext()
        if (request.isEmpty()) {
            throw InvalidRequestException("validation_failed", "At least one field is required.")
        }
        val amended =
            sets.amend(
                AmendAccountMappingSetCommand(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    setId = id,
                    expectedRowVersion = requireNotNull(request.rowVersion),
                    name = request.name,
                    description =
                        when (val patch = request.description.toPatch()) {
                            is Patch.Set -> Patch.Set(patch.value.blankToNull())
                            Patch.Unchanged -> Patch.Unchanged
                        },
                    mappings = request.mappings?.toMappings(),
                ),
            )
        return amended.toResponse()
    }

    /** Submits a draft account mapping set for approval. */
    @PostMapping("/{id}/submit")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('account_mapping.propose')")
    @Operation(
        summary = "Submit an account mapping set",
        description =
            "Submits a `DRAFT` set by its author. Its mappings are checked against their " +
                "accounts and against the approved posting rules that would use it.",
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
            description = "Mapping set submitted",
            content = [Content(schema = Schema(implementation = AccountMappingSetResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "Mapping set not found in the tenant"),
        ApiResponse(
            responseCode = "409",
            description = "Not a draft, or an approved rule could not post through it",
        ),
    )
    fun submit(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: RecordVersionRequest?,
    ): AccountMappingSetResponse {
        val context = contexts.requireTenantContext()
        return sets
            .submit(
                AccountMappingSetDecisionCommand(
                    context.organisationId,
                    context.actorId,
                    id,
                    expectedRowVersion = request?.rowVersion,
                ),
            ).toResponse()
    }

    /** Approves a pending account mapping set. */
    @PostMapping("/{id}/approve")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('account_mapping.approve')")
    @Operation(
        summary = "Approve an account mapping set",
        description =
            "Approves a pending set, which makes it one a posting may resolve its roles through. " +
                "Its creator and its submitter cannot approve it.",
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
            description = "Mapping set approved",
            content = [Content(schema = Schema(implementation = AccountMappingSetResponse::class))],
        ),
        ApiResponse(
            responseCode = "403",
            description = "The caller created or submitted the set",
        ),
        ApiResponse(responseCode = "404", description = "Mapping set not found in the tenant"),
        ApiResponse(
            responseCode = "409",
            description = "Not pending, or an account or rule no longer allows it",
        ),
    )
    fun approve(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: RecordVersionRequest?,
    ): AccountMappingSetResponse {
        val context = contexts.requireTenantContext()
        return sets
            .approve(
                AccountMappingSetDecisionCommand(
                    context.organisationId,
                    context.actorId,
                    id,
                    expectedRowVersion = request?.rowVersion,
                ),
            ).toResponse()
    }

    /** Returns a pending account mapping set to draft, with a reason. */
    @PostMapping("/{id}/return")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('account_mapping.approve')")
    @Operation(
        summary = "Return an account mapping set to draft",
        description = "Returns a pending set to `DRAFT` with a reason, for its author to amend.",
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
            description = "Mapping set returned to draft",
            content = [Content(schema = Schema(implementation = AccountMappingSetResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "Mapping set not found in the tenant"),
        ApiResponse(responseCode = "409", description = "Not pending approval"),
        ApiResponse(responseCode = "422", description = "The reason is missing or too long"),
    )
    fun returnToDraft(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: AccountMappingReasonRequest?,
    ): AccountMappingSetResponse {
        val context = contexts.requireTenantContext()
        return sets
            .returnToDraft(
                AccountMappingSetDecisionCommand(
                    context.organisationId,
                    context.actorId,
                    id,
                    request?.reason,
                    request?.rowVersion,
                ),
            ).toResponse()
    }

    /** Withdraws a draft account mapping set, with a reason. */
    @PostMapping("/{id}/cancel")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAnyAuthority('account_mapping.propose', 'account_mapping.approve')")
    @Operation(
        summary = "Cancel an account mapping set",
        description =
            "Withdraws a `DRAFT` set with a reason. Its author may; anyone else needs " +
                "`account_mapping.approve`, to recover an orphaned draft.",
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
            description = "Mapping set cancelled",
            content = [Content(schema = Schema(implementation = AccountMappingSetResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "Mapping set not found in the tenant"),
        ApiResponse(responseCode = "409", description = "Not a draft"),
        ApiResponse(responseCode = "422", description = "The reason is missing or too long"),
    )
    fun cancel(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: AccountMappingReasonRequest?,
    ): AccountMappingSetResponse {
        val context = contexts.requireTenantContext()
        return sets
            .cancel(
                AccountMappingSetDecisionCommand(
                    context.organisationId,
                    context.actorId,
                    id,
                    request?.reason,
                    request?.rowVersion,
                ),
            ).toResponse()
    }

    /** Retires an approved account mapping set, with a reason. */
    @PostMapping("/{id}/retire")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('account_mapping.approve')")
    @Operation(
        summary = "Retire an account mapping set",
        description =
            "Retires an approved set with a reason, so it resolves no new posting. The person " +
                "who approved it cannot retire it.",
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
            description = "Mapping set retired",
            content = [Content(schema = Schema(implementation = AccountMappingSetResponse::class))],
        ),
        ApiResponse(responseCode = "403", description = "The caller approved the set"),
        ApiResponse(responseCode = "404", description = "Mapping set not found in the tenant"),
        ApiResponse(responseCode = "409", description = "Not an approved set"),
        ApiResponse(responseCode = "422", description = "The reason is missing or too long"),
    )
    fun retire(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: AccountMappingReasonRequest?,
    ): AccountMappingSetResponse {
        val context = contexts.requireTenantContext()
        return sets
            .retire(
                AccountMappingSetDecisionCommand(
                    context.organisationId,
                    context.actorId,
                    id,
                    request?.reason,
                    request?.rowVersion,
                ),
            ).toResponse()
    }
}
