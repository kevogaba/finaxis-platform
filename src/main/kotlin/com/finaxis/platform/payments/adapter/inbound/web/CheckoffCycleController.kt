package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.CheckoffCycleResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.CheckoffLineResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.OpenCheckoffCycleRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.RequestCheckoffScheduleRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.application.checkoff.CheckoffCycleService
import com.finaxis.platform.payments.application.checkoff.CheckoffFilter
import com.finaxis.platform.payments.application.checkoff.CheckoffQueryService
import com.finaxis.platform.payments.domain.CheckoffCycleStatus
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
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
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
 * What employers are asked to deduct from their staff each month (#575, ADR 0067 M15). The reads
 * carry no `@PreAuthorize`: the `@GatedRead` service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.CHECKOFF_CYCLES, version = ApiPaths.VERSION)
@Tag(name = "Check-off", description = "Deductions by employers (#575)")
@SecurityRequirement(name = "bearer-key")
class CheckoffCycleController(
    private val service: CheckoffCycleService,
    private val reads: CheckoffQueryService,
) {
    /** Opens the month of an employer. */
    @PostMapping
    @PreAuthorize("hasAuthority('${PaymentPermissions.CHECKOFF_PREPARE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Open a check-off cycle",
        description =
            "Opens the month of an ACTIVE employer: the one of the business date, or the next " +
                "one. An employer has one cycle for each month. Requires `checkoff.prepare` " +
                "tenant-wide.",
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
            description = "Cycle opened",
            content = [Content(schema = Schema(implementation = CheckoffCycleResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "No employer has this id in the tenant"),
        ApiResponse(
            responseCode = "409",
            description =
                "The employer is not in use, has a cycle for the month, or the business day is " +
                    "not open",
        ),
        ApiResponse(responseCode = "422", description = "The period is not one that can be opened"),
    )
    fun open(
        @Valid @RequestBody request: OpenCheckoffCycleRequest,
    ): ResponseEntity<CheckoffCycleResponse> =
        ResponseEntity
            .status(HttpStatus.CREATED)
            .body(
                service
                    .open(
                        PaymentCaller.tenant(),
                        checkNotNull(request.employerId),
                        checkNotNull(request.period),
                    ).toResponse(),
            )

    /** Asks for the deduction schedule. */
    @PostMapping("/{checkoff_cycle_id}/schedule")
    @PreAuthorize("hasAuthority('${PaymentPermissions.CHECKOFF_PREPARE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Ask for a deduction schedule",
        description =
            "Asks for the list of what each member who works for the employer should pay in the " +
                "month. It is built after the answer: read the cycle until it is no longer " +
                "BUILDING. A schedule that is there already is replaced. Requires " +
                "`checkoff.prepare` tenant-wide.",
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
            description = "The cycle, BUILDING",
            content = [Content(schema = Schema(implementation = CheckoffCycleResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No check-off cycle has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The cycle is not OPEN or SCHEDULED, its month is over, or the business day is " +
                    "not open",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The file profile is not an active one of the kind CHECKOFF_SCHEDULE",
        ),
    )
    fun requestSchedule(
        @PathVariable("checkoff_cycle_id") cycleId: UUID,
        @Valid @RequestBody request: RequestCheckoffScheduleRequest,
    ): CheckoffCycleResponse =
        service
            .requestSchedule(
                PaymentCaller.tenant(),
                cycleId,
                checkNotNull(request.scheduleProfileId),
            ).toResponse()

    /** Closes a cycle for good. */
    @PostMapping("/{checkoff_cycle_id}/close")
    @PreAuthorize("hasAuthority('${PaymentPermissions.CHECKOFF_PREPARE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Close a check-off cycle",
        description =
            "Closes the cycle for good, from the last day of its month: it takes no remittance " +
                "any more and its files are destroyed. What stayed unpaid is overdue on the " +
                "next schedule. Requires `checkoff.prepare` tenant-wide.",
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
            description = "The cycle, CLOSED",
            content = [Content(schema = Schema(implementation = CheckoffCycleResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No check-off cycle has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The cycle is BUILDING or CLOSED, its month is not over, a remittance of it is " +
                    "not finished, or the business day is not open",
        ),
    )
    fun close(
        @PathVariable("checkoff_cycle_id") cycleId: UUID,
    ): CheckoffCycleResponse = service.close(PaymentCaller.tenant(), cycleId).toResponse()

    /** Lists the tenant's cycles. */
    @GetMapping
    @Operation(
        summary = "List check-off cycles",
        description =
            "Lists the tenant's cycles, the latest month first, of one employer and status when " +
                "given. Requires `checkoff.view` tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Check-off cycle page"),
        ApiResponse(responseCode = "400", description = "A page, size or filter is not valid"),
    )
    fun list(
        @RequestParam("employer_id", required = false) employerId: UUID?,
        @RequestParam(required = false) status: CheckoffCycleStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<CheckoffCycleResponse> {
        val result =
            reads.list(PaymentCaller.tenant(), CheckoffFilter(employerId, status), page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one cycle. */
    @GetMapping("/{checkoff_cycle_id}")
    @Operation(
        summary = "Read a check-off cycle",
        description =
            "Returns one cycle with its schedule, or why the last one could not be built. " +
                "Requires `checkoff.view` tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The check-off cycle"),
        ApiResponse(
            responseCode = "404",
            description = "No check-off cycle has this id in the tenant",
        ),
    )
    fun get(
        @PathVariable("checkoff_cycle_id") cycleId: UUID,
    ): CheckoffCycleResponse = reads.get(PaymentCaller.tenant(), cycleId).toResponse()

    /** Lists the lines of the schedule. */
    @GetMapping("/{checkoff_cycle_id}/lines")
    @Operation(
        summary = "List the lines of a deduction schedule",
        description =
            "Lists what each member should pay to each obligation, by member, and who was left " +
                "out and why. `excluded` shows only those left out, or only the others. " +
                "Requires `checkoff.view` tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Schedule line page"),
        ApiResponse(responseCode = "400", description = "A page, size or filter is not valid"),
        ApiResponse(
            responseCode = "404",
            description = "No check-off cycle has this id in the tenant",
        ),
    )
    fun lines(
        @PathVariable("checkoff_cycle_id") cycleId: UUID,
        @RequestParam(required = false) excluded: Boolean?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<CheckoffLineResponse> {
        val caller = PaymentCaller.tenant()
        val currency = reads.get(caller, cycleId).currencyCode
        val result = reads.lines(caller, cycleId, excluded, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse(currency) },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Downloads the file of the schedule. */
    @GetMapping("/{checkoff_cycle_id}/file")
    @Operation(
        summary = "Download the file of a deduction schedule",
        description =
            "Returns the file for the employer; each download is audited. It names members and " +
                "their payroll numbers. Requires `checkoff.prepare` tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The file"),
        ApiResponse(
            responseCode = "404",
            description = "No check-off cycle has this id in the tenant, or it has no schedule",
        ),
        ApiResponse(
            responseCode = "503",
            description = "The document store cannot be used (`document_store.unavailable`)",
        ),
    )
    fun download(
        @PathVariable("checkoff_cycle_id") cycleId: UUID,
    ): ResponseEntity<ByteArray> =
        ResponseEntity
            .ok()
            .contentType(MediaType.APPLICATION_OCTET_STREAM)
            .cacheControl(CacheControl.noStore())
            .header("X-Content-Type-Options", "nosniff")
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment")
            .body(reads.download(PaymentCaller.tenant(), cycleId))
}
