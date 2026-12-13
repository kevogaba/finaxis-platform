package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.CreatePostingRuleRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.CreatePostingRuleVersionRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.PostingRuleDryRunRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.PostingRuleDryRunResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.PostingRuleResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.PostingRuleVersionResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.PostingRuleVersionSummaryResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.blankToNull
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toFacts
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toLegs
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toSelector
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toSummaryResponse
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.rules.CreatePostingRuleCommand
import com.finaxis.platform.accounting.application.rules.CreatePostingRuleVersionCommand
import com.finaxis.platform.accounting.application.rules.ListPostingRuleVersionsQuery
import com.finaxis.platform.accounting.application.rules.ListPostingRulesQuery
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunCommand
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunMode
import com.finaxis.platform.accounting.application.rules.PostingRuleQueryService
import com.finaxis.platform.accounting.application.rules.PostingRuleService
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
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.net.URI
import java.util.UUID

/**
 * REST controller for posting rules and their versions' creation, and the dry run (ADR 0051,
 * issue #52).
 *
 * The caller is the ambient accounting context, never the body. Each mutation is a SERIALIZABLE
 * idempotent route whose service joins the transaction the accounting boundary opened and reads
 * its result back through a gated read by key. The dry run is a read-only `POST` that takes the
 * same boundary (decision 4): it joins it harmlessly and a replay returns the stored answer.
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_POSTING_RULES, version = ApiPaths.VERSION)
@Tag(name = "Posting rules", description = "Posting-rule and version APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
// Required endpoint-level OpenAPI response documentation is intentionally colocated.
@Suppress("LargeClass", "TooManyFunctions")
class PostingRuleController(
    private val contexts: AccountingContextLookup,
    private val rules: PostingRuleService,
    private val queries: PostingRuleQueryService,
) {
    /** Lists the tenant's rules. */
    @GetMapping
    @PreAuthorize("hasAuthority('posting_rule.view')")
    @Operation(
        summary = "List posting rules",
        description =
            "Lists the tenant's rules in code order, one keyset page at a time (`cursor` is the " +
                "`next_cursor` of the previous page), optionally only those of one `event_code`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Rule page"),
        ApiResponse(
            responseCode = "400",
            description = "Invalid cursor, event code or page size",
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
        @RequestParam(name = "event_code", required = false) eventCode: String?,
    ): ApiKeysetPage<PostingRuleResponse> {
        val context = contexts.requireTenantContext()
        val result =
            queries.listRules(
                ListPostingRulesQuery(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    eventCode = parsePostingRuleEventCode(eventCode),
                    afterCode = parsePostingRuleCursor(cursor),
                    pageSize = size,
                ),
            )
        return ApiKeysetPage(
            items = result.items.map { it.toResponse() },
            nextCursor = result.nextCursor,
            pageSize = result.pageSize,
        )
    }

    /** Reads one rule. */
    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('posting_rule.view')")
    @Operation(summary = "Get posting rule", description = "Reads one rule of the tenant.")
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Rule",
            content = [Content(schema = Schema(implementation = PostingRuleResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Rule not found in the tenant",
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
    ): PostingRuleResponse {
        val context = contexts.requireTenantContext()
        return queries.getRule(context.organisationId, id, context.actorId).toResponse()
    }

    /** Lists the versions of one rule. */
    @GetMapping("/{id}/versions")
    @PreAuthorize("hasAuthority('posting_rule.view')")
    @Operation(
        summary = "List posting-rule versions",
        description =
            "Lists the versions of one rule, newest first, one keyset page at a time " +
                "(`cursor` is the `next_cursor` of the previous page).",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Version page"),
        ApiResponse(
            responseCode = "400",
            description = "Invalid cursor, event code or page size",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Rule not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun versions(
        @PathVariable id: UUID,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) size: Int?,
    ): ApiKeysetPage<PostingRuleVersionSummaryResponse> {
        val context = contexts.requireTenantContext()
        val result =
            queries.listVersions(
                ListPostingRuleVersionsQuery(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    ruleId = id,
                    beforeVersionNumber = parsePostingRuleVersionCursor(cursor),
                    pageSize = size,
                ),
            )
        return ApiKeysetPage(
            items = result.items.map { it.toSummaryResponse() },
            nextCursor = result.nextCursor,
            pageSize = result.pageSize,
        )
    }

    /** Adds a rule, with no versions yet. */
    @PostMapping
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('posting_rule.create')")
    @Operation(
        summary = "Create posting rule",
        description =
            "Adds a rule answering one event, with optional product-class and currency " +
                "dimensions. A rule has no status; it resolves postings once a version of it is " +
                "approved.",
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
            description = "Rule created",
            content = [Content(schema = Schema(implementation = PostingRuleResponse::class))],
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
            responseCode = "409",
            description = "A rule with this code or selector already exists",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun create(
        @RequestBody @Valid request: CreatePostingRuleRequest,
    ): ResponseEntity<PostingRuleResponse> {
        val context = contexts.requireTenantContext()
        val created =
            rules.createRule(
                CreatePostingRuleCommand(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    code = requireNotNull(request.code),
                    name = requireNotNull(request.name),
                    selector = requireNotNull(request.selector).toSelector(),
                    description = request.description.blankToNull(),
                ),
            )
        val body =
            queries.getRule(context.organisationId, created.id, context.actorId).toResponse()
        return ResponseEntity
            .created(URI.create("${ApiPaths.ACCOUNTING_POSTING_RULES}/${created.id}"))
            .body(body)
    }

    /** Adds the next draft version of a rule, with its legs. */
    @PostMapping("/{id}/versions")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('posting_rule.update')")
    @Operation(
        summary = "Create posting-rule version",
        description =
            "Adds the next DRAFT version of a rule, effective from a date, with its legs " +
                "numbered by position. A rule has at most one draft or pending version at a time.",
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
            description = "Draft version created",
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
            description = "Rule not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "The rule already has a draft or pending version",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun createVersion(
        @PathVariable id: UUID,
        @RequestBody @Valid request: CreatePostingRuleVersionRequest,
    ): ResponseEntity<PostingRuleVersionResponse> {
        val context = contexts.requireTenantContext()
        val created =
            rules.createVersion(
                CreatePostingRuleVersionCommand(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    ruleId = id,
                    effectiveFrom = requireNotNull(request.effectiveFrom),
                    legs = requireNotNull(request.legs).toLegs(),
                    description = request.description.blankToNull(),
                ),
            )
        val body = versionResponse(queries, context.organisationId, created.id, context.actorId)
        return ResponseEntity
            .created(URI.create("${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/${created.id}"))
            .body(body)
    }

    /** Asks what a posting of facts would do on a date, without posting. */
    @PostMapping("/dry-run")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('posting_rule.view')")
    @Operation(
        summary = "Dry-run a posting",
        description =
            "Resolves the event, product class and facts against the approved versions in force " +
                "on the posting date, exactly as a posting would, and returns the legs without " +
                "posting. Nothing is written. `STRICT` (the default) refuses what a posting " +
                "would refuse; `REPORT_PROBLEM` returns the first eligibility defect on " +
                "`problem` and still returns the legs. A rule that cannot be resolved is " +
                "refused in both modes. It is a POST for its body only: the idempotency key " +
                "replays the stored answer.",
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
            description = "What the posting would do",
            content = [Content(schema = Schema(implementation = PostingRuleDryRunResponse::class))],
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
            responseCode = "422",
            description = "No rule resolves the event, or the posting would be refused",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun dryRun(
        @RequestBody @Valid request: PostingRuleDryRunRequest,
    ): PostingRuleDryRunResponse {
        val context = contexts.requireTenantContext()
        return rules
            .dryRun(
                PostingRuleDryRunCommand(
                    context = context,
                    intent =
                        PostingIntent.Facts(
                            eventCode = requireNotNull(request.eventCode),
                            facts = request.facts.toFacts(),
                            productClass = request.productClass,
                        ),
                    postingDate = requireNotNull(request.postingDate),
                    mode = request.mode ?: PostingRuleDryRunMode.STRICT,
                ),
            ).toResponse()
    }
}

/** Reads one version back by key, with its legs, in one gated snapshot. */
internal fun versionResponse(
    queries: PostingRuleQueryService,
    organisationId: UUID,
    versionId: UUID,
    actorId: UUID,
): PostingRuleVersionResponse =
    queries.getVersionWithLegs(organisationId, versionId, actorId).let {
        it.version.toResponse(it.legs)
    }

/** The cursor of the rule listing: the last rule code of the previous page, as returned. */
internal fun parsePostingRuleCursor(raw: String?): String? =
    if (raw.isNullOrEmpty()) {
        null
    } else {
        raw.takeIf { RULE_CODE.matches(it) } ?: throw invalidCursor()
    }

/** The cursor of the version listing: the lowest version number of the previous page. */
internal fun parsePostingRuleVersionCursor(raw: String?): Int? =
    if (raw.isNullOrEmpty()) {
        null
    } else {
        raw.toIntOrNull()?.takeIf { it > 0 } ?: throw invalidCursor()
    }

/** The `event_code` filter, validated as a rule's own event code is. */
internal fun parsePostingRuleEventCode(raw: String?): String? =
    if (raw.isNullOrEmpty()) {
        null
    } else {
        raw.takeIf { EVENT_CODE.matches(it) }
            ?: throw InvalidRequestException(INVALID_PARAMETER, "The event code is not valid.")
    }

private val RULE_CODE = Regex("^[A-Za-z0-9._-]{1,64}$")
private val EVENT_CODE = Regex("^[A-Z][A-Z0-9_]{0,63}$")

private fun invalidCursor() = InvalidRequestException(INVALID_PARAMETER, "The cursor is not valid.")
