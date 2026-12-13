package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.CURRENCY_CODE_PATTERN
import com.finaxis.platform.accounting.adapter.inbound.web.dto.CreateGlAccountRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.GL_ACCOUNT_DESCRIPTION_MAX_LENGTH
import com.finaxis.platform.accounting.adapter.inbound.web.dto.GlAccountAncestryResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.GlAccountResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.GlAccountTransitionRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.UpdateGlAccountRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.blankToNull
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toPatch
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.application.ChartOfAccountsService
import com.finaxis.platform.accounting.application.CreateGlAccountCommand
import com.finaxis.platform.accounting.application.GlAccountLifecycleService
import com.finaxis.platform.accounting.application.GlAccountTransitionCommand
import com.finaxis.platform.accounting.application.ListGlAccountsCommand
import com.finaxis.platform.accounting.application.UpdateGlAccountCommand
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ApiKeysetPage
import com.finaxis.platform.common.web.api.ApiProblem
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
import java.util.Optional
import java.util.UUID

/**
 * REST controller for the chart of accounts (ADR 0051, issue #52).
 *
 * The caller is the ambient accounting context, never the body: every command is built from
 * [AccountingContextLookup] and the resource ids of the path. Each mutation is a SERIALIZABLE
 * idempotent route whose service joins the transaction the accounting boundary opened, and reads
 * its result back through the gated [ChartOfAccountsService.get].
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_GL_ACCOUNTS, version = ApiPaths.VERSION)
@Tag(name = "Chart of accounts", description = "General-ledger account APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
// Required endpoint-level OpenAPI response documentation is intentionally colocated.
@Suppress("LargeClass", "TooManyFunctions")
class GlAccountController(
    private val contexts: AccountingContextLookup,
    private val chart: ChartOfAccountsService,
    private val lifecycle: GlAccountLifecycleService,
) {
    /** Lists the tenant's chart in code order, one keyset page at a time. */
    @GetMapping
    @PreAuthorize("hasAuthority('gl_account.view')")
    @Operation(
        summary = "List GL accounts",
        description =
            "Lists the chart of accounts in code order. `cursor` is the `next_cursor` of the " +
                "previous page, which is the last account code returned; omit it for the first " +
                "page. `size` defaults to and is capped by the platform's pagination " +
                "properties. Cancelled drafts are not listed. `control=true` lists only the " +
                "control accounts (the accounts a reconciliation run names), `control=false` " +
                "only the others; absent lists every account.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Chart page"),
        ApiResponse(
            responseCode = "400",
            description = "Invalid cursor or page size",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun list(
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) size: Int?,
        @RequestParam(required = false) control: Boolean?,
    ): ApiKeysetPage<GlAccountResponse> {
        val context = contexts.requireTenantContext()
        val after = parseGlAccountCursor(cursor)
        val page =
            chart.list(
                ListGlAccountsCommand(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    afterCode = after,
                    pageSize = size,
                    isControlAccount = control,
                ),
            )
        return ApiKeysetPage(
            items = page.accounts.map { it.toResponse() },
            nextCursor = page.nextCursor?.value,
            pageSize = page.pageSize,
        )
    }

    /** Reads one account. */
    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('gl_account.view')")
    @Operation(summary = "Get GL account", description = "Reads one account of the tenant.")
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Account",
            content = [Content(schema = Schema(implementation = GlAccountResponse::class))],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Account not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun get(
        @PathVariable id: UUID,
    ): GlAccountResponse {
        val context = contexts.requireTenantContext()
        return chart.get(context.organisationId, id, context.actorId).toResponse()
    }

    /** Reads the ancestors of one account, root first. */
    @GetMapping("/{id}/ancestry")
    @PreAuthorize("hasAuthority('gl_account.view')")
    @Operation(
        summary = "Get GL account ancestry",
        description =
            "The account's ancestors, root first, not including the account itself. Bounded by " +
                "the chart's maximum depth, so it is not paged.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Ancestors",
            content = [Content(schema = Schema(implementation = GlAccountAncestryResponse::class))],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Account not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun ancestry(
        @PathVariable id: UUID,
    ): GlAccountAncestryResponse {
        val context = contexts.requireTenantContext()
        return GlAccountAncestryResponse(
            chart.ancestry(context.organisationId, id, context.actorId).map { it.toResponse() },
        )
    }

    /** Adds a draft account to the chart. */
    @PostMapping
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('gl_account.create')")
    @Operation(
        summary = "Create GL account draft",
        description =
            "Adds an account to the chart in DRAFT. The maker is the caller; it is approved by " +
                "someone else after it is submitted.",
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
            description = "Draft created",
            content = [Content(schema = Schema(implementation = GlAccountResponse::class))],
        ),
        ApiResponse(
            responseCode = "400",
            description = "Invalid request",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Account code already in use",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "422",
            description = "Unusable currency, or a currency or designation the account cannot hold",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun create(
        @RequestBody @Valid request: CreateGlAccountRequest,
    ): ResponseEntity<GlAccountResponse> {
        val context = contexts.requireTenantContext()
        val command =
            invalidParameterOnIllegalArgument("The account is not valid.") {
                CreateGlAccountCommand(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    code = AccountCode.of(requireNotNull(request.code)),
                    name = requireNotNull(request.name),
                    accountClass = requireNotNull(request.accountClass),
                    usage = requireNotNull(request.usage),
                    parentAccountId = request.parentAccountId,
                    description = request.description.blankToNull(),
                    isContraAccount = request.isContraAccount,
                    manualPostingAllowed = request.manualPostingAllowed,
                    isControlAccount = request.isControlAccount,
                    controlSubledgerKind = request.controlSubledgerKind,
                    currencyCode = request.currencyCode,
                    designation = request.designation,
                )
            }
        val created = chart.create(command)
        val body = chart.get(context.organisationId, created.id, context.actorId).toResponse()
        return ResponseEntity
            .created(URI.create("${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/${created.id}"))
            .body(body)
    }

    /** Amends a draft or active account. */
    @PatchMapping("/{id}")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('gl_account.update')")
    @Operation(
        summary = "Update GL account",
        description =
            "Amends an account. Absent fields are unchanged; an explicit null `description`, " +
                "`parent_account_id` or `control_subledger_kind` clears it. A draft is amended " +
                "by its author only.",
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
            description = "Account amended",
            content = [Content(schema = Schema(implementation = GlAccountResponse::class))],
        ),
        ApiResponse(
            responseCode = "400",
            description = "Invalid request",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Account not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Account not amendable, or code in use",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "422",
            description = "Unusable currency, or a currency or designation the account cannot hold",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun update(
        @PathVariable id: UUID,
        @RequestBody @Valid request: UpdateGlAccountRequest,
    ): GlAccountResponse {
        val context = contexts.requireTenantContext()
        if (request.isEmpty()) {
            throw InvalidRequestException("validation_failed", "At least one field is required.")
        }
        val command = updateCommand(context, id, request)
        chart.update(command)
        return chart.get(context.organisationId, id, context.actorId).toResponse()
    }

    /** Submits a draft account for approval. */
    @PostMapping("/{id}/submit")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('gl_account.submit')")
    @Operation(
        summary = "Submit GL account",
        description = "Submits a draft account for approval. Only its author may.",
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
            description = "Account submitted",
            content = [Content(schema = Schema(implementation = GlAccountResponse::class))],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content =
                [
                    Content(
                        mediaType = "application/problem+json",
                        schema = Schema(implementation = ApiProblem::class),
                    ),
                ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Account not found",
            content =
                [
                    Content(
                        mediaType = "application/problem+json",
                        schema = Schema(implementation = ApiProblem::class),
                    ),
                ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Illegal transition",
            content =
                [
                    Content(
                        mediaType = "application/problem+json",
                        schema = Schema(implementation = ApiProblem::class),
                    ),
                ],
        ),
    )
    fun submit(
        @PathVariable id: UUID,
        @RequestBody(required = false) @Valid request: GlAccountTransitionRequest?,
    ): GlAccountResponse = transition(id, request) { lifecycle.submit(it) }

    /** Approves a submitted account. */
    @PostMapping("/{id}/approve")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('gl_account.approve')")
    @Operation(
        summary = "Approve GL account",
        description =
            "Approves a submitted account, which becomes ACTIVE. Neither its author nor its " +
                "latest submitter may.",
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
            description = "Account approved",
            content = [Content(schema = Schema(implementation = GlAccountResponse::class))],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content =
                [
                    Content(
                        mediaType = "application/problem+json",
                        schema = Schema(implementation = ApiProblem::class),
                    ),
                ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Account not found",
            content =
                [
                    Content(
                        mediaType = "application/problem+json",
                        schema = Schema(implementation = ApiProblem::class),
                    ),
                ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Illegal transition",
            content =
                [
                    Content(
                        mediaType = "application/problem+json",
                        schema = Schema(implementation = ApiProblem::class),
                    ),
                ],
        ),
    )
    fun approve(
        @PathVariable id: UUID,
        @RequestBody(required = false) @Valid request: GlAccountTransitionRequest?,
    ): GlAccountResponse = transition(id, request) { lifecycle.approve(it) }

    /** Rejects a submitted account back to draft. */
    @PostMapping("/{id}/reject")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('gl_account.approve')")
    @Operation(
        summary = "Reject GL account",
        description = "Rejects a submitted account back to DRAFT. A reason is required.",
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
            description = "Account rejected",
            content = [Content(schema = Schema(implementation = GlAccountResponse::class))],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content =
                [
                    Content(
                        mediaType = "application/problem+json",
                        schema = Schema(implementation = ApiProblem::class),
                    ),
                ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Account not found",
            content =
                [
                    Content(
                        mediaType = "application/problem+json",
                        schema = Schema(implementation = ApiProblem::class),
                    ),
                ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Illegal transition",
            content =
                [
                    Content(
                        mediaType = "application/problem+json",
                        schema = Schema(implementation = ApiProblem::class),
                    ),
                ],
        ),
    )
    fun reject(
        @PathVariable id: UUID,
        @RequestBody(required = false) @Valid request: GlAccountTransitionRequest?,
    ): GlAccountResponse = transition(id, request) { lifecycle.reject(it) }

    /** Withdraws an active account from use. */
    @PostMapping("/{id}/deactivate")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('gl_account.deactivate')")
    @Operation(
        summary = "Deactivate GL account",
        description = "Withdraws an ACTIVE account from use. A reason is required.",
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
            description = "Account deactivated",
            content = [Content(schema = Schema(implementation = GlAccountResponse::class))],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content =
                [
                    Content(
                        mediaType = "application/problem+json",
                        schema = Schema(implementation = ApiProblem::class),
                    ),
                ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Account not found",
            content =
                [
                    Content(
                        mediaType = "application/problem+json",
                        schema = Schema(implementation = ApiProblem::class),
                    ),
                ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Illegal transition",
            content =
                [
                    Content(
                        mediaType = "application/problem+json",
                        schema = Schema(implementation = ApiProblem::class),
                    ),
                ],
        ),
    )
    fun deactivate(
        @PathVariable id: UUID,
        @RequestBody(required = false) @Valid request: GlAccountTransitionRequest?,
    ): GlAccountResponse = transition(id, request) { lifecycle.deactivate(it) }

    /** Cancels a stranded draft, an administrator's act. */
    @PostMapping("/{id}/cancel")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('accounting_draft.cancel')")
    @Operation(
        summary = "Cancel stranded GL account draft",
        description =
            "Cancels a DRAFT whose author can no longer act, which frees its code. A break-glass " +
                "act: it needs `accounting_draft.cancel` and a reason.",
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
            description = "Draft cancelled",
            content = [Content(schema = Schema(implementation = GlAccountResponse::class))],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content =
                [
                    Content(
                        mediaType = "application/problem+json",
                        schema = Schema(implementation = ApiProblem::class),
                    ),
                ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Account not found",
            content =
                [
                    Content(
                        mediaType = "application/problem+json",
                        schema = Schema(implementation = ApiProblem::class),
                    ),
                ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Illegal transition",
            content =
                [
                    Content(
                        mediaType = "application/problem+json",
                        schema = Schema(implementation = ApiProblem::class),
                    ),
                ],
        ),
    )
    fun cancel(
        @PathVariable id: UUID,
        @RequestBody(required = false) @Valid request: GlAccountTransitionRequest?,
    ): GlAccountResponse = transition(id, request) { lifecycle.cancelStranded(it) }

    private fun transition(
        id: UUID,
        request: GlAccountTransitionRequest?,
        act: (GlAccountTransitionCommand) -> Unit,
    ): GlAccountResponse {
        val context = contexts.requireTenantContext()
        act(
            GlAccountTransitionCommand(
                organisationId = context.organisationId,
                accountId = id,
                actorId = context.actorId,
                reason = request?.reason,
            ),
        )
        return chart.get(context.organisationId, id, context.actorId).toResponse()
    }

    private fun updateCommand(
        context: AccountingContext,
        id: UUID,
        request: UpdateGlAccountRequest,
    ): UpdateGlAccountCommand {
        val description = request.description?.orElse(null)
        if (description != null && description.length > GL_ACCOUNT_DESCRIPTION_MAX_LENGTH) {
            throw InvalidRequestException(
                "validation_failed",
                "description must be at most $GL_ACCOUNT_DESCRIPTION_MAX_LENGTH characters.",
            )
        }
        val currencyCode = request.currencyCode?.let { requireCurrencyShape(it) }
        return invalidParameterOnIllegalArgument("The account is not valid.") {
            UpdateGlAccountCommand(
                organisationId = context.organisationId,
                actorId = context.actorId,
                accountId = id,
                code = request.code?.let { AccountCode.of(it) },
                name = request.name,
                description = request.descriptionPatch(),
                usage = request.usage,
                parentAccountId = request.parentAccountId.toPatch(),
                manualPostingAllowed = request.manualPostingAllowed,
                isControlAccount = request.isControlAccount,
                controlSubledgerKind = request.controlSubledgerKind.toPatch(),
                currencyCode = currencyCode,
                designation = request.designation.toPatch(),
            )
        }
    }

    /** The currency of a patch: it is not clearable, so an explicit null is a 400. */
    private fun requireCurrencyShape(currency: Optional<String>): String {
        val value = currency.orElse(null)
        if (value == null || !CURRENCY_SHAPE.matches(value)) {
            throw InvalidRequestException(
                "validation_failed",
                "currency_code must be three capital letters and cannot be cleared.",
            )
        }
        return value
    }

    private companion object {
        val CURRENCY_SHAPE = Regex(CURRENCY_CODE_PATTERN)
    }
}
