package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.CreateTillRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.TillResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.TillSessionResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.UpdateTillRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.toNewTill
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.application.till.TillFilter
import com.finaxis.platform.payments.application.till.TillQueryService
import com.finaxis.platform.payments.application.till.TillService
import com.finaxis.platform.payments.application.till.TillSessionService
import com.finaxis.platform.payments.application.till.UpdateTillCommand
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.TillStatus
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
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * The tills and vaults of the tenant's branches (#570, ADR 0067 M10). The reads carry no
 * `@PreAuthorize`: the target-aware `@GatedRead` service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.TILLS, version = ApiPaths.VERSION)
@Tag(name = "Tills", description = "Tills and vaults and who holds them (#570)")
@SecurityRequirement(name = "bearer-key")
class TillController(
    private val reads: TillQueryService,
    private val tills: TillService,
    private val sessions: TillSessionService,
) {
    /** Lists tills by code. */
    @GetMapping
    @Operation(
        summary = "List tills",
        description =
            "Lists tills and vaults by code, of one status or branch when given. Requires " +
                "`till.view`; a branch-scoped caller sees their branches' tills.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Till page"),
        ApiResponse(responseCode = "400", description = "The page, size or status is not valid"),
    )
    fun list(
        @RequestParam(required = false) status: TillStatus?,
        @RequestParam("branch_id", required = false) branchId: UUID?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<TillResponse> {
        val filter = TillFilter(status, branchId)
        val result = reads.tills(PaymentCaller.tenant(), filter, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one till. */
    @GetMapping("/{till_id}")
    @Operation(
        summary = "Read a till",
        description =
            "Returns one till with its cash balance. Requires `till.view` at its branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The till"),
        ApiResponse(
            responseCode = "404",
            description = "No till has this id; only a tenant-wide caller is told so",
        ),
    )
    fun get(
        @PathVariable("till_id") tillId: UUID,
    ): TillResponse = reads.till(PaymentCaller.tenant(), tillId).toResponse()

    /** Lists a till's sessions, latest first. */
    @GetMapping("/{till_id}/sessions")
    @Operation(
        summary = "List a till's sessions",
        description =
            "Lists the days of the people who held the till, latest first. Requires " +
                "`till.view` at its branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Till session page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
        ApiResponse(
            responseCode = "404",
            description = "No till has this id; only a tenant-wide caller is told so",
        ),
    )
    fun sessions(
        @PathVariable("till_id") tillId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<TillSessionResponse> {
        val caller = PaymentCaller.tenant()
        val currency = reads.till(caller, tillId).currencyCode
        val result = reads.sessions(caller, tillId, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse(currency) },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Creates a till or vault. */
    @PostMapping
    @PreAuthorize("hasAuthority('${PaymentPermissions.TILL_MANAGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Create a till",
        description =
            "Creates an empty till or vault in an active branch, in the functional " +
                "currency. A branch has one active vault. A TILL needs a cash limit. Requires " +
                "`till.manage` at the branch.",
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
            description = "Till created",
            content = [Content(schema = Schema(implementation = TillResponse::class))],
        ),
        ApiResponse(
            responseCode = "409",
            description = "The code is taken, or the branch has an active vault",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The branch is not active, or a value is not admissible",
        ),
    )
    fun create(
        @RequestBody @Valid request: CreateTillRequest,
    ): ResponseEntity<TillResponse> =
        ResponseEntity
            .status(HttpStatus.CREATED)
            .body(tills.create(PaymentCaller.tenant(), request.toNewTill()).toResponse())

    /** Changes a till's name and limit. */
    @PutMapping("/{till_id}")
    @PreAuthorize("hasAuthority('${PaymentPermissions.TILL_MANAGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Edit a till",
        description =
            "Replaces the name and cash limit of an ACTIVE till. A lower limit may leave " +
                "it over the limit. Requires `till.manage` at its branch.",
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
            description = "The till",
            content = [Content(schema = Schema(implementation = TillResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No till has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The till is closed, or changed since it was read",
        ),
        ApiResponse(responseCode = "422", description = "A value is not admissible"),
    )
    fun update(
        @PathVariable("till_id") tillId: UUID,
        @RequestBody @Valid request: UpdateTillRequest,
    ): TillResponse =
        tills
            .update(
                PaymentCaller.tenant(),
                UpdateTillCommand(
                    tillId = tillId,
                    rowVersion = checkNotNull(request.rowVersion),
                    name = checkNotNull(request.name),
                    cashLimit = request.cashLimit?.toBigDecimal(),
                ),
            ).toResponse()

    /** Closes a till for good. */
    @PostMapping("/{till_id}/close")
    @PreAuthorize("hasAuthority('${PaymentPermissions.TILL_MANAGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Close a till",
        description =
            "Closes an empty till that nobody holds, for good. Its code is never used " +
                "again. Requires `till.manage` at its branch.",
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
            description = "The till",
            content = [Content(schema = Schema(implementation = TillResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No till has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The till is closed, holds cash or has a session that is not closed",
        ),
    )
    fun close(
        @PathVariable("till_id") tillId: UUID,
    ): TillResponse = tills.close(PaymentCaller.tenant(), tillId).toResponse()

    /** Takes a till for the day. */
    @PostMapping("/{till_id}/sessions")
    @PreAuthorize("hasAuthority('${PaymentPermissions.SESSION_OPERATE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Open a till session",
        description =
            "The caller takes the till for the open business day. A person has one " +
                "session a day, and a till one that is not closed. Requires " +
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
            responseCode = "201",
            description = "Till session opened",
            content = [Content(schema = Schema(implementation = TillSessionResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No till has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The till is closed or held, the caller had a session today, or the day " +
                    "is not open",
        ),
    )
    fun open(
        @PathVariable("till_id") tillId: UUID,
    ): ResponseEntity<TillSessionResponse> {
        val caller = PaymentCaller.tenant()
        val session = sessions.open(caller, tillId)
        return ResponseEntity
            .status(HttpStatus.CREATED)
            .body(session.toResponse(reads.till(caller, tillId).currencyCode))
    }
}
