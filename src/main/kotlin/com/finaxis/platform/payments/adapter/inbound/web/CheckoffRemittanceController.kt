package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.CheckoffRemittanceLineResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.CheckoffRemittanceResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.CheckoffRemittanceSummaryResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.RemittanceReasonRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.SubmitRemittanceRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.toCommand
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.withoutTypedText
import com.finaxis.platform.payments.application.checkoff.CheckoffRemittanceQueryService
import com.finaxis.platform.payments.application.checkoff.CheckoffRemittanceService
import com.finaxis.platform.payments.application.checkoff.RemittanceLineFilter
import com.finaxis.platform.payments.application.checkoff.UploadRemittanceCommand
import com.finaxis.platform.payments.domain.CheckoffVariance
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
import org.springframework.http.HttpEntity
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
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
import io.swagger.v3.oas.annotations.parameters.RequestBody as OpenApiRequestBody

/**
 * What employers say they deducted, and the payments that bring it (#581, ADR 0067 M15). The reads
 * carry no `@PreAuthorize`: the `@GatedRead` service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.CHECKOFF_REMITTANCES, version = ApiPaths.VERSION)
@Tag(name = "Check-off", description = "Deductions by employers (#575)")
@SecurityRequirement(name = "bearer-key")
@Validated
class CheckoffRemittanceController(
    private val service: CheckoffRemittanceService,
    private val reads: CheckoffRemittanceQueryService,
) {
    /** Uploads what an employer deducted. The body is the file's bytes. */
    @PostMapping(consumes = [MediaType.APPLICATION_OCTET_STREAM_VALUE])
    @PreAuthorize("hasAuthority('${PaymentPermissions.CHECKOFF_PREPARE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Upload what an employer deducted",
        description =
            "The body is the employer's file, at most 10 MiB and 150,000 lines, laid out as the " +
                "file profile says: " +
                "a payroll number and an amount on each line. It is read after the answer: read " +
                "the remittance until it is no longer UPLOADED. It is then READ, with what " +
                "differs from the schedule by person, or REFUSED with what is wrong by line, and " +
                "a refused file is destroyed. No money moves yet. Requires `checkoff.prepare` " +
                "tenant-wide.",
        parameters = [
            Parameter(
                name = "Idempotency-Key",
                description = "Optional UUID; the server generates one when omitted.",
                `in` = ParameterIn.HEADER,
                schema = Schema(type = "string", format = "uuid"),
            ),
        ],
        requestBody =
            OpenApiRequestBody(
                required = true,
                content = [
                    Content(
                        mediaType = MediaType.APPLICATION_OCTET_STREAM_VALUE,
                        schema = Schema(type = "string", format = "binary"),
                    ),
                ],
            ),
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "201",
            description = "File stored; its reading is queued",
            content = [
                Content(schema = Schema(implementation = CheckoffRemittanceResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No check-off cycle has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The cycle has no schedule or is closed, another remittance of it is not " +
                    "finished, or it has this file already",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The file profile is not an active one of the kind CHECKOFF_REMITTANCE, or the " +
                    "file is empty or not text",
        ),
        ApiResponse(
            responseCode = "503",
            description = "The document store cannot be used (`document_store.unavailable`)",
        ),
    )
    fun upload(
        @RequestParam("checkoff_cycle_id") cycleId: UUID,
        @RequestParam("file_profile_id") profileId: UUID,
        file: HttpEntity<ByteArray>,
    ): ResponseEntity<CheckoffRemittanceResponse> =
        ResponseEntity
            .status(HttpStatus.CREATED)
            .body(
                service
                    .upload(
                        PaymentCaller.tenant(),
                        UploadRemittanceCommand(cycleId, profileId, file.body ?: ByteArray(0)),
                    ).toResponse()
                    .withoutTypedText(),
            )

    /** Names the employer's payment, and who it leaves unpaid. */
    @PostMapping("/{checkoff_remittance_id}/submit")
    @PreAuthorize("hasAuthority('${PaymentPermissions.CHECKOFF_PREPARE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Join a remittance to its payment",
        description =
            "Names the receipt that holds the employer's payment. What the file " +
                "says, less who stays unpaid, must be exactly that payment. When it " +
                "covers the whole file everybody is credited at once, without a second " +
                "person; otherwise the remittance is PENDING until another person " +
                "approves who stays unpaid. A person is named by `line_id` or by the " +
                "`payroll_number` of the employer's own list, and `unpaid_variances` names " +
                "everybody of a difference. Requires `checkoff.prepare` tenant-wide.",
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
            description = "The remittance, APPROVED or PENDING",
            content = [
                Content(schema = Schema(implementation = CheckoffRemittanceResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No remittance has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The remittance is not READ, another one has this payment, undoing the " +
                    "payment waits for a decision, or the business day is not open",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The receipt is no payment of the cycle's employer, an unpaid line is " +
                    "not of the file or more than it says, or the amounts do not add up",
        ),
    )
    fun submit(
        @PathVariable("checkoff_remittance_id") remittanceId: UUID,
        @Valid @RequestBody request: SubmitRemittanceRequest,
    ): CheckoffRemittanceResponse =
        service
            .submit(PaymentCaller.tenant(), remittanceId, request.toCommand())
            .toResponse()
            .withoutTypedText()

    /** Agrees to who stays unpaid. */
    @PostMapping("/{checkoff_remittance_id}/approve")
    @PreAuthorize("hasAuthority('${PaymentPermissions.CHECKOFF_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve who stays unpaid",
        description =
            "Credits everybody else. The person who submitted the remittance may " +
                "not approve it, unless the tenant switched " +
                "`require_maker_checker_for_checkoff_shortfalls` off. Requires " +
                "`checkoff.approve` tenant-wide.",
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
            description = "The remittance, APPROVED; the crediting is queued",
            content = [
                Content(schema = Schema(implementation = CheckoffRemittanceResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No remittance has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The remittance is not PENDING, or the business day is not open",
        ),
    )
    fun approve(
        @PathVariable("checkoff_remittance_id") remittanceId: UUID,
    ): CheckoffRemittanceResponse =
        service
            .approve(PaymentCaller.tenant(), remittanceId)
            .toResponse()
            .withoutTypedText()

    /** Refuses who stays unpaid. */
    @PostMapping("/{checkoff_remittance_id}/reject")
    @PreAuthorize("hasAuthority('${PaymentPermissions.CHECKOFF_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject who stays unpaid",
        description =
            "Refuses it with a reason and destroys the file; it is uploaded again " +
                "to start over. Never the person who submitted it. Requires " +
                "`checkoff.approve` tenant-wide.",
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
            description = "The remittance, REJECTED",
            content = [
                Content(schema = Schema(implementation = CheckoffRemittanceResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No remittance has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The remittance is not PENDING",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The reason is missing or longer than 500 characters",
        ),
    )
    fun reject(
        @PathVariable("checkoff_remittance_id") remittanceId: UUID,
        @Valid @RequestBody request: RemittanceReasonRequest,
    ): CheckoffRemittanceResponse =
        service
            .reject(PaymentCaller.tenant(), remittanceId, request.reason)
            .toResponse()
            .withoutTypedText()

    /** Drops a remittance nobody was credited from. */
    @PostMapping("/{checkoff_remittance_id}/withdraw")
    @PreAuthorize("hasAuthority('${PaymentPermissions.CHECKOFF_PREPARE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw a remittance",
        description =
            "Drops a remittance that is READ or PENDING and destroys its file. Once " +
                "it is PENDING, only the person who submitted it may. Requires " +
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
            description = "The remittance, WITHDRAWN",
            content = [
                Content(schema = Schema(implementation = CheckoffRemittanceResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No remittance has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The remittance is not READ or PENDING",
        ),
    )
    fun withdraw(
        @PathVariable("checkoff_remittance_id") remittanceId: UUID,
    ): CheckoffRemittanceResponse =
        service
            .withdraw(PaymentCaller.tenant(), remittanceId)
            .toResponse()
            .withoutTypedText()

    /** Has the crediting go on. */
    @PostMapping("/{checkoff_remittance_id}/credit")
    @PreAuthorize("hasAuthority('${PaymentPermissions.CHECKOFF_PREPARE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Go on crediting a remittance",
        description =
            "Queues the crediting of whoever is left again, once what stopped it is " +
                "over, such as a closed business day. Nobody is credited twice. " +
                "Requires `checkoff.prepare` tenant-wide.",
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
            description = "The remittance, APPROVED; its crediting is queued",
            content = [
                Content(schema = Schema(implementation = CheckoffRemittanceResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No remittance has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The remittance is not APPROVED, or the business day is not open",
        ),
    )
    fun resume(
        @PathVariable("checkoff_remittance_id") remittanceId: UUID,
    ): CheckoffRemittanceResponse =
        service
            .resume(PaymentCaller.tenant(), remittanceId)
            .toResponse()
            .withoutTypedText()

    /** Lists the remittances of a cycle. */
    @GetMapping
    @Operation(
        summary = "List the remittances of a cycle",
        description =
            "Lists what the employer sent for the cycle, the latest first. Requires " +
                "`checkoff.view` tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Remittance page"),
        ApiResponse(responseCode = "400", description = "The cycle is missing, or a page or size"),
        ApiResponse(
            responseCode = "404",
            description = "No check-off cycle has this id in the tenant",
        ),
    )
    fun list(
        @RequestParam("checkoff_cycle_id") cycleId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<CheckoffRemittanceResponse> {
        val result = reads.list(PaymentCaller.tenant(), cycleId, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one remittance. */
    @GetMapping("/{checkoff_remittance_id}")
    @Operation(
        summary = "Read a remittance",
        description =
            "Returns one remittance with its payment and decision, or why it was refused. " +
                "Requires `checkoff.view` tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The remittance"),
        ApiResponse(
            responseCode = "404",
            description = "No remittance has this id in the tenant",
        ),
    )
    fun get(
        @PathVariable("checkoff_remittance_id") remittanceId: UUID,
    ): CheckoffRemittanceResponse = reads.get(PaymentCaller.tenant(), remittanceId).toResponse()

    /** Adds up a remittance. */
    @GetMapping("/{checkoff_remittance_id}/summary")
    @Operation(
        summary = "Add up a remittance",
        description =
            "For each difference from the schedule: how many people have it, what was asked of " +
                "them, what the file says and what stays unpaid. Also how many people the " +
                "payment credits, and how many of them have their receipt. Requires " +
                "`checkoff.view` tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "What the remittance comes to"),
        ApiResponse(
            responseCode = "404",
            description = "No remittance has this id in the tenant",
        ),
    )
    fun summary(
        @PathVariable("checkoff_remittance_id") remittanceId: UUID,
    ): CheckoffRemittanceSummaryResponse =
        reads.summary(PaymentCaller.tenant(), remittanceId).toResponse()

    /** Lists the people of a remittance. */
    @GetMapping("/{checkoff_remittance_id}/lines")
    @Operation(
        summary = "List the lines of a remittance",
        description =
            "Lists what was deducted from each person in the order of the file, then whoever the " +
                "file leaves out: of one `variance`, of one `member_id`, and only who stays " +
                "`unpaid`, in full or in part, or only who does not, when given. Requires " +
                "`checkoff.view` tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Remittance line page"),
        ApiResponse(responseCode = "400", description = "A page, size or filter is not valid"),
        ApiResponse(
            responseCode = "404",
            description = "No remittance has this id in the tenant",
        ),
    )
    @Suppress("LongParameterList") // Spring binds each query parameter to an argument.
    fun lines(
        @PathVariable("checkoff_remittance_id") remittanceId: UUID,
        @RequestParam(required = false) variance: CheckoffVariance?,
        @RequestParam("member_id", required = false) memberId: UUID?,
        @RequestParam(required = false) unpaid: Boolean?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<CheckoffRemittanceLineResponse> {
        val filter = RemittanceLineFilter(variance, memberId, unpaid)
        val lines = reads.lines(PaymentCaller.tenant(), remittanceId, filter, page, size)
        return apiPageOf(
            items = lines.page.items.map { it.toResponse(lines.currencyCode) },
            number = page,
            size = size,
            totalItems = lines.page.totalItems,
        )
    }
}
