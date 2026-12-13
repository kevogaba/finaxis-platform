package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.AmendPostingRuleVersionRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.POSTING_RULE_DESCRIPTION_MAX_LENGTH
import com.finaxis.platform.accounting.adapter.inbound.web.dto.PostingRuleTransitionRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.PostingRuleVersionPreviewResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.PostingRuleVersionResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.PreviewPostingRuleVersionRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.RetirePostingRuleVersionRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.SubmitPostingRuleVersionRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.blankToNull
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toFacts
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toLegs
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toPatch
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.application.Patch
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.rules.PatchPostingRuleVersionCommand
import com.finaxis.platform.accounting.application.rules.PostingRuleDraftPatchService
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunMode
import com.finaxis.platform.accounting.application.rules.PostingRuleQueryService
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.application.rules.PostingRuleVersionTransitionCommand
import com.finaxis.platform.accounting.application.rules.PreviewPostingRuleVersionCommand
import com.finaxis.platform.accounting.application.rules.SubmitPostingRuleVersionCommand
import com.finaxis.platform.common.application.InvalidRequestException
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
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDate
import java.util.UUID

/**
 * REST controller for posting-rule versions: read, amend, the maker-checker lifecycle and the
 * preview (ADR 0051, issue #52).
 *
 * The caller is the ambient accounting context, never the body. Each mutation is a SERIALIZABLE
 * idempotent route whose service joins the transaction the accounting boundary opened, and reads
 * the version back with its legs through the gated reads. The preview is a read-only `POST` that
 * takes the same boundary (decision 4); its `REPEATABLE READ` request joins the stronger
 * `SERIALIZABLE` transaction, which the service's snapshot guard accepts.
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_POSTING_RULE_VERSIONS, version = ApiPaths.VERSION)
@Tag(name = "Posting rules", description = "Posting-rule and version APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
// Required endpoint-level OpenAPI response documentation is intentionally colocated.
@Suppress("LargeClass", "TooManyFunctions")
class PostingRuleVersionController(
    private val contexts: AccountingContextLookup,
    private val rules: PostingRuleService,
    private val drafts: PostingRuleDraftPatchService,
    private val queries: PostingRuleQueryService,
) {
    /** Reads one version with its legs. */
    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('posting_rule.view')")
    @Operation(
        summary = "Get posting-rule version",
        description = "Reads one version of the tenant's rules with its legs inline.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Version",
            content = [
                Content(
                    schema = Schema(implementation = PostingRuleVersionResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Version not found in the tenant",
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
    ): PostingRuleVersionResponse {
        val context = contexts.requireTenantContext()
        return versionResponse(queries, context.organisationId, id, context.actorId)
    }

    /** Amends a draft version. */
    @PatchMapping("/{id}")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('posting_rule.update')")
    @Operation(
        summary = "Update posting-rule version",
        description =
            "Amends a DRAFT version by its author only. `row_version` is required and must be " +
                "the version's current one, or the amendment is refused as stale. Absent fields " +
                "are unchanged; `legs` replaces the whole leg set; an explicit null " +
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
            description = "Version amended",
            content = [
                Content(
                    schema = Schema(implementation = PostingRuleVersionResponse::class),
                ),
            ],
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
            responseCode = "404",
            description = "Version not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Version not a draft, or amended since it was read",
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
        @RequestBody @Valid request: AmendPostingRuleVersionRequest,
    ): PostingRuleVersionResponse {
        val context = contexts.requireTenantContext()
        if (request.isEmpty()) {
            throw InvalidRequestException("validation_failed", "At least one field is required.")
        }
        val description = request.description?.orElse(null)
        if (description != null && description.length > POSTING_RULE_DESCRIPTION_MAX_LENGTH) {
            throw InvalidRequestException(
                "validation_failed",
                "description must be at most $POSTING_RULE_DESCRIPTION_MAX_LENGTH characters.",
            )
        }
        drafts.patch(
            PatchPostingRuleVersionCommand(
                organisationId = context.organisationId,
                actorId = context.actorId,
                versionId = id,
                expectedRowVersion = requireNotNull(request.rowVersion),
                effectiveFrom = request.effectiveFrom,
                legs = request.legs?.toLegs(),
                description =
                    when (val patch = request.description.toPatch()) {
                        is Patch.Set -> Patch.Set(patch.value.blankToNull())
                        Patch.Unchanged -> Patch.Unchanged
                    },
            ),
        )
        return versionResponse(queries, context.organisationId, id, context.actorId)
    }

    /** Submits a draft for approval, previewing its legs against sample facts. */
    @PostMapping("/{id}/submit")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('posting_rule.submit')")
    @Operation(
        summary = "Submit posting-rule version",
        description =
            "Submits a DRAFT version for approval, by its author only. `preview_facts` are the " +
                "sample facts the legs are allocated over and validated against, as a posting " +
                "would be; a submission without them is refused.",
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
            description = "Version submitted",
            content = [
                Content(
                    schema = Schema(implementation = PostingRuleVersionResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Version not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Illegal transition",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun submit(
        @PathVariable id: UUID,
        @RequestBody(required = false) @Valid request: SubmitPostingRuleVersionRequest?,
    ): PostingRuleVersionResponse {
        val context = contexts.requireTenantContext()
        rules.submit(
            SubmitPostingRuleVersionCommand(
                organisationId = context.organisationId,
                actorId = context.actorId,
                versionId = id,
                previewFacts = request?.previewFacts.toFacts(),
            ),
        )
        return versionResponse(queries, context.organisationId, id, context.actorId)
    }

    /** Approves a submitted version, which becomes ACTIVE. */
    @PostMapping("/{id}/approve")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('posting_rule.approve')")
    @Operation(
        summary = "Approve posting-rule version",
        description =
            "Approves a submitted version, which becomes ACTIVE and supersedes the rule's " +
                "previous head. Neither its author nor its latest submitter may.",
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
            description = "Version approved",
            content = [
                Content(
                    schema = Schema(implementation = PostingRuleVersionResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Version not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Illegal transition",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun approve(
        @PathVariable id: UUID,
        @RequestBody(required = false) @Valid request: PostingRuleTransitionRequest?,
    ): PostingRuleVersionResponse = transition(id, request?.reason) { rules.approve(it) }

    /** Rejects a submitted version back to DRAFT. */
    @PostMapping("/{id}/reject")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('posting_rule.approve')")
    @Operation(
        summary = "Reject posting-rule version",
        description = "Returns a submitted version to DRAFT. A reason is required.",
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
            description = "Version rejected",
            content = [
                Content(
                    schema = Schema(implementation = PostingRuleVersionResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Version not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Illegal transition",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun reject(
        @PathVariable id: UUID,
        @RequestBody(required = false) @Valid request: PostingRuleTransitionRequest?,
    ): PostingRuleVersionResponse = transition(id, request?.reason) { rules.reject(it) }

    /** Withdraws a draft version. */
    @PostMapping("/{id}/cancel")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAnyAuthority('posting_rule.update', 'posting_rule.approve')")
    @Operation(
        summary = "Cancel posting-rule version",
        description =
            "Withdraws a DRAFT version so it stops blocking the rule's next one. A reason is " +
                "required. Its author may under `posting_rule.update`; anyone else needs " +
                "`posting_rule.approve`.",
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
            description = "Version cancelled",
            content = [
                Content(
                    schema = Schema(implementation = PostingRuleVersionResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Version not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Illegal transition",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun cancel(
        @PathVariable id: UUID,
        @RequestBody(required = false) @Valid request: PostingRuleTransitionRequest?,
    ): PostingRuleVersionResponse = transition(id, request?.reason) { rules.cancel(it) }

    /** Retires the rule's active version on a date. */
    @PostMapping("/{id}/retire")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('posting_rule.approve')")
    @Operation(
        summary = "Retire posting-rule version",
        description =
            "Closes an ACTIVE version on `effective_to`, which may not precede the tenant's " +
                "business date. A reason and the date are required; the approver may not retire " +
                "what they approved.",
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
            description = "Version retired",
            content = [
                Content(
                    schema = Schema(implementation = PostingRuleVersionResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Version not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Illegal transition",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun retire(
        @PathVariable id: UUID,
        @RequestBody(required = false) @Valid request: RetirePostingRuleVersionRequest?,
    ): PostingRuleVersionResponse =
        transition(id, request?.reason, request?.effectiveTo) {
            rules.retire(it)
        }

    /** Asks what one named version would post for sample facts, without selecting or posting. */
    @PostMapping("/{id}/preview")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('posting_rule.view')")
    @Operation(
        summary = "Preview posting-rule version",
        description =
            "Allocates the legs of the named version over the facts, whatever its status, " +
                "bypassing rule selection, so a checker sees a DRAFT or PENDING_APPROVAL " +
                "version's legs before approving them. The version's status and window come " +
                "back beside the legs; read them. `REPORT_PROBLEM` (the default) returns the " +
                "first eligibility defect on `problem`; `STRICT` refuses it as a posting would. " +
                "Nothing is written, and no lock is taken: an account reported postable can be " +
                "deactivated a moment later. It is a POST for its body only.",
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
            description = "What the version would post",
            content = [
                Content(schema = Schema(implementation = PostingRuleVersionPreviewResponse::class)),
            ],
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
            responseCode = "404",
            description = "Version not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun preview(
        @PathVariable id: UUID,
        @RequestBody @Valid request: PreviewPostingRuleVersionRequest,
    ): PostingRuleVersionPreviewResponse {
        val context = contexts.requireTenantContext()
        return rules
            .previewVersion(
                PreviewPostingRuleVersionCommand(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    versionId = id,
                    facts = request.facts.toFacts(),
                    mode = request.mode ?: PostingRuleDryRunMode.REPORT_PROBLEM,
                ),
            ).toResponse()
    }

    private fun transition(
        id: UUID,
        reason: String?,
        effectiveTo: LocalDate? = null,
        act: (PostingRuleVersionTransitionCommand) -> Unit,
    ): PostingRuleVersionResponse {
        val context = contexts.requireTenantContext()
        act(
            PostingRuleVersionTransitionCommand(
                organisationId = context.organisationId,
                actorId = context.actorId,
                versionId = id,
                reason = reason,
                effectiveTo = effectiveTo,
            ),
        )
        return versionResponse(queries, context.organisationId, id, context.actorId)
    }
}
