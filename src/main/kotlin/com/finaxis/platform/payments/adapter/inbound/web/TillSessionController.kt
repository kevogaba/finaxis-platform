package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.CashReasonRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.CountTillRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.MyTillResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.TillMovementResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.TillSessionResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.toCounts
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.till.TillQueryService
import com.finaxis.platform.payments.application.till.TillSession
import com.finaxis.platform.payments.application.till.TillSessionService
import com.finaxis.platform.payments.application.till.TillVarianceService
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
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * One person's day at a till (#570, ADR 0067 M10): counted, closed and, by somebody else, opened
 * again. The reads carry no `@PreAuthorize`: the target-aware `@GatedRead` service methods are
 * their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.TILL_SESSIONS, version = ApiPaths.VERSION)
@Tag(name = "Till sessions", description = "The days of the people who hold the tills (#570)")
@SecurityRequirement(name = "bearer-key")
class TillSessionController(
    private val reads: TillQueryService,
    private val sessions: TillSessionService,
    private val variances: TillVarianceService,
) {
    /** Reads the caller's own till. */
    @GetMapping("/mine")
    @Operation(
        summary = "Read my till",
        description =
            "Returns the till the caller holds, their session at it and what its movements add " +
                "up to: the session they still have to close, or else theirs of the current " +
                "business date. `till` and `session` are null when they hold none. Requires " +
                "`till.view`.",
    )
    @ApiResponses(ApiResponse(responseCode = "200", description = "The caller's till"))
    fun mine(): MyTillResponse = reads.mine(PaymentCaller.tenant()).toResponse()

    /** Reads one session. */
    @GetMapping("/{till_session_id}")
    @Operation(
        summary = "Read a till session",
        description =
            "Returns one session and what it was counted as. Requires `till.view` at the " +
                "branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The till session"),
        ApiResponse(
            responseCode = "404",
            description = "No till session has this id; only a tenant-wide caller is told so",
        ),
    )
    fun get(
        @PathVariable("till_session_id") sessionId: UUID,
    ): TillSessionResponse = respond { caller -> reads.session(caller, sessionId) }

    /** Lists a session's movements. */
    @GetMapping("/{till_session_id}/movements")
    @Operation(
        summary = "List a session's movements",
        description =
            "Lists what changed the cash of the till in the session, in order or, with " +
                "`newest_first`, latest first, and the receipt, payout or transfer behind " +
                "each. Requires `till.view` at the branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Till movement page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
        ApiResponse(
            responseCode = "404",
            description = "No till session has this id; only a tenant-wide caller is told so",
        ),
    )
    fun movements(
        @PathVariable("till_session_id") sessionId: UUID,
        @RequestParam("newest_first", defaultValue = "false") newestFirst: Boolean,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<TillMovementResponse> {
        val caller = PaymentCaller.tenant()
        val tillId = reads.session(caller, sessionId).tillId
        val currency = reads.till(caller, tillId).currencyCode
        val result = reads.movements(caller, sessionId, newestFirst, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse(currency) },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Counts the cash. */
    @PostMapping("/{till_session_id}/count")
    @PreAuthorize("hasAuthority('${PaymentPermissions.SESSION_OPERATE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Count a till",
        description =
            "Counts the cash of an OPEN session, which then takes no more. A difference " +
                "needs a reason and waits for approval. Only the person who holds the till " +
                "may. Requires `till_session.operate` at its branch.",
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
            description = "The till session",
            content = [Content(schema = Schema(implementation = TillSessionResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No till session has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The session is not OPEN"),
        ApiResponse(
            responseCode = "422",
            description =
                "A note or coin is not one the society counts, or a difference has no " +
                    "reason",
        ),
    )
    fun count(
        @PathVariable("till_session_id") sessionId: UUID,
        @RequestBody @Valid request: CountTillRequest,
    ): TillSessionResponse =
        respond { caller ->
            sessions.count(caller, sessionId, request.toCounts(), request.varianceReason)
        }

    /** Drops the count. */
    @PostMapping("/{till_session_id}/resume")
    @PreAuthorize("hasAuthority('${PaymentPermissions.SESSION_OPERATE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Resume a till session",
        description =
            "Drops the count of a BALANCING session on its own business date, to count " +
                "again or serve on. Not once a difference was approved. Only the person who " +
                "holds the till may. Requires `till_session.operate` at its branch.",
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
            description = "The till session",
            content = [Content(schema = Schema(implementation = TillSessionResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No till session has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The session is not BALANCING, its day has passed, or its difference was " +
                    "approved",
        ),
    )
    fun resume(
        @PathVariable("till_session_id") sessionId: UUID,
    ): TillSessionResponse = respond { caller -> sessions.resume(caller, sessionId) }

    /** Approves the difference. */
    @PostMapping("/{till_session_id}/variance/approve")
    @PreAuthorize("hasAuthority('${PaymentPermissions.SESSION_SUPERVISE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Approve a till's excess or shortage",
        description =
            "Posts the difference of a counted session to cash over and short, on today's " +
                "business date, and makes the till hold what was counted. Another person " +
                "than the one who holds the till approves, unless the tenant switched " +
                "`require_maker_checker_for_till_variances` off. To refuse a count, have it " +
                "made again. Requires `till_session.supervise` at its branch, and to be " +
                "working in that branch.",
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
            description = "The till session",
            content = [Content(schema = Schema(implementation = TillSessionResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No till session has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "No difference waits, cash moved since the count, the business day is not " +
                    "open, or the payments mapping set is missing",
        ),
    )
    fun approveVariance(
        @PathVariable("till_session_id") sessionId: UUID,
    ): TillSessionResponse = respond { caller -> variances.approve(caller, sessionId) }

    /** Closes the session. */
    @PostMapping("/{till_session_id}/close")
    @PreAuthorize("hasAuthority('${PaymentPermissions.SESSION_OPERATE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Close a till session",
        description =
            "Ends a counted session once no difference waits: a till is empty, a vault " +
                "holds what was counted. Only the person who holds the till may. Requires " +
                "`till_session.operate` at its branch.",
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
            description = "The till session",
            content = [Content(schema = Schema(implementation = TillSessionResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No till session has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The session is not BALANCING, a difference waits, or the till holds " +
                    "something else",
        ),
    )
    fun close(
        @PathVariable("till_session_id") sessionId: UUID,
    ): TillSessionResponse = respond { caller -> sessions.close(caller, sessionId) }

    /** Opens another person's session again. */
    @PostMapping("/{till_session_id}/reopen")
    @PreAuthorize("hasAuthority('${PaymentPermissions.SESSION_SUPERVISE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reopen a till session",
        description =
            "Opens another person's CLOSED session again on its own business date, with a " +
                "reason of 1 to 500 characters. Requires `till_session.supervise` at its " +
                "branch.",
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
            description = "The till session",
            content = [Content(schema = Schema(implementation = TillSessionResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No till session has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The session is not CLOSED, its day has passed, or the till is held or " +
                    "closed",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing or longer than 500 characters",
        ),
    )
    fun reopen(
        @PathVariable("till_session_id") sessionId: UUID,
        @RequestBody @Valid request: CashReasonRequest,
    ): TillSessionResponse =
        respond { caller -> sessions.reopen(caller, sessionId, request.reason) }

    private fun respond(act: (PaymentActor) -> TillSession): TillSessionResponse {
        val caller = PaymentCaller.tenant()
        val session = act(caller)
        return session.toResponse(reads.till(caller, session.tillId).currencyCode)
    }
}
