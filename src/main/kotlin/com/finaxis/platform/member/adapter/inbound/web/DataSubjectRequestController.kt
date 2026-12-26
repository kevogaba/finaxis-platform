package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.ApproveErasureRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.CompleteDataSubjectRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.DataSubjectMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.DataSubjectRequestResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.DataSubjectResponsePeriodResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.ExpiredRecordResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberDataExportResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.OpenDataSubjectRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.RefuseDataSubjectRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.toMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.privacy.DataSubjectRequestService
import com.finaxis.platform.member.application.privacy.MemberErasureService
import com.finaxis.platform.member.application.privacy.OpenDataSubjectRequestCommand
import com.finaxis.platform.member.application.privacy.RefuseDataSubjectRequestCommand
import com.finaxis.platform.member.application.query.DataSubjectExportService
import com.finaxis.platform.member.application.query.DataSubjectRequestFilter
import com.finaxis.platform.member.application.query.DataSubjectRequestQueryService
import com.finaxis.platform.member.application.query.MemberPeopleQueryService
import com.finaxis.platform.member.domain.DataSubjectRequestStatus
import com.finaxis.platform.member.domain.MemberPermissions
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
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
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/** The data protection officer's work: the data-subject requests (#542). */
@RestController
@RequestMapping(ApiPaths.Routes.DATA_SUBJECT_REQUESTS, version = ApiPaths.VERSION)
@Tag(name = "Data-subject requests", description = "Access, correction, erasure and objection")
@SecurityRequirement(name = "bearer-key")
@Validated
class DataSubjectRequestController(
    private val requests: DataSubjectRequestService,
    private val erasures: MemberErasureService,
    private val reads: DataSubjectRequestQueryService,
    private val exports: DataSubjectExportService,
    private val people: MemberPeopleQueryService,
) {
    /** Record a data-subject request. */
    @PostMapping()
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('${MemberPermissions.REQUEST_MANAGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Record a data-subject request",
        description =
            "Records a request for ACCESS, RECTIFICATION, ERASURE or OBJECTION. Where the " +
                "regulatory pack states a response period it sets `due_on`; otherwise " +
                "`due_on` is required. Requires `data_subject_request.manage`.",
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
        ApiResponse(responseCode = "201", description = "Recorded"),
        ApiResponse(
            responseCode = "404",
            description = "No member has this id",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The member is erased",
        ),
        ApiResponse(
            responseCode = "422",
            description = "A receipt or due date not accepted",
        ),
    )
    fun open(
        @RequestBody @Valid request: OpenDataSubjectRequest,
    ): DataSubjectMutationResponse =
        requests
            .open(
                OpenDataSubjectRequestCommand(
                    actor = MemberCaller.tenant(),
                    memberId = checkNotNull(request.memberId),
                    kind = checkNotNull(request.kind),
                    receivedOn = request.receivedOn,
                    dueOn = request.dueOn,
                ),
            ).toMutationResponse()

    /** List data-subject requests. */
    @GetMapping("")
    @PreAuthorize("hasAuthority('${MemberPermissions.REQUEST_VIEW}')")
    @Operation(
        summary = "List data-subject requests",
        description =
            "Nearest deadline first. `overdue` true keeps the open requests past their " +
                "due date on today's business date; `member_id` keeps one member's. Requires " +
                "`data_subject_request.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Request page"),
    )
    fun list(
        @RequestParam(required = false) status: DataSubjectRequestStatus?,
        @RequestParam(defaultValue = "false") overdue: Boolean,
        @RequestParam(required = false, name = "member_id") memberId: UUID?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<DataSubjectRequestResponse> {
        val filter = DataSubjectRequestFilter(status, overdue, memberId, page, size)
        val result = reads.list(MemberCaller.tenant(), filter)
        return apiPageOf(
            items =
                people.name(
                    result.items.map { it.toResponse() },
                    MemberPermissions.REQUEST_VIEW,
                ),
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Read the response period. */
    @GetMapping("/response-period")
    @PreAuthorize("hasAuthority('${MemberPermissions.REQUEST_MANAGE}')")
    @Operation(
        summary = "Read the period to answer a data-subject request",
        description =
            "The days the regulatory pack states, or null where it states none and a request " +
                "must carry a `due_on`. Requires `data_subject_request.manage`.",
    )
    @ApiResponses(ApiResponse(responseCode = "200", description = "The period"))
    fun responsePeriod() =
        DataSubjectResponsePeriodResponse(reads.responseDays(MemberCaller.tenant()))

    /** List records past retention. */
    @GetMapping("/expired-records")
    @PreAuthorize("hasAuthority('${MemberPermissions.REQUEST_VIEW}')")
    @Operation(
        summary = "List records past retention",
        description =
            "Rejected and withdrawn applications closed a year ago or more, and former " +
                "members past the tenant's `member_exited_retention_years`. Nothing is erased " +
                "by the system. Requires `data_subject_request.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Record page"),
    )
    fun expiredRecords(
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<ExpiredRecordResponse> {
        val result = reads.expiredRecords(MemberCaller.tenant(), page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Read a data-subject request. */
    @GetMapping("/{request_id}")
    @PreAuthorize("hasAuthority('${MemberPermissions.REQUEST_VIEW}')")
    @Operation(
        summary = "Read a data-subject request",
        description =
            "An erasure also shows the member's name, number and status as `subject`. " +
                "Requires `data_subject_request.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The request"),
        ApiResponse(
            responseCode = "404",
            description = "No request has this id",
        ),
    )
    fun getRequest(
        @PathVariable("request_id") requestId: UUID,
    ): DataSubjectRequestResponse =
        people.name(
            reads.get(MemberCaller.tenant(), requestId).toResponse(),
            MemberPermissions.REQUEST_VIEW,
        )

    /** Export a member's personal data. */
    @GetMapping("/{request_id}/export")
    @PreAuthorize("hasAuthority('${MemberPermissions.REQUEST_MANAGE}')")
    @Operation(
        summary = "Export a member's personal data",
        description =
            "Answers one open ACCESS request with every record held of the member, ended " +
                "and replaced ones marked with `ended_at`, as a JSON file to download. The " +
                "member's identifiers are in full; other people's contacts and identification " +
                "numbers are masked. It is not stored, every export is audited, and it has its " +
                "own rate limit. Requires `data_subject_request.manage`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The member's personal data"),
        ApiResponse(
            responseCode = "404",
            description = "No request has this id",
        ),
        ApiResponse(
            responseCode = "409",
            description = "Not an open access request, or the member is erased",
        ),
    )
    fun export(
        @PathVariable("request_id") requestId: UUID,
    ): ResponseEntity<MemberDataExportResponse> =
        ResponseEntity
            .ok()
            .header(
                HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition
                    .attachment()
                    .filename("data-export-$requestId.json")
                    .build()
                    .toString(),
            ).body(exports.export(MemberCaller.tenant(), requestId).toResponse())

    /** Complete a data-subject request. */
    @PostMapping("/{request_id}/complete")
    @PreAuthorize("hasAuthority('${MemberPermissions.REQUEST_MANAGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Complete a data-subject request",
        description =
            "Records how an open request was answered. An erasure is approved instead. " +
                "Requires `data_subject_request.manage`.",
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
        ApiResponse(responseCode = "200", description = "Completed"),
        ApiResponse(
            responseCode = "404",
            description = "No request has this id",
        ),
        ApiResponse(
            responseCode = "409",
            description = "Answered already, or an erasure",
        ),
    )
    fun complete(
        @PathVariable("request_id") requestId: UUID,
        @RequestBody @Valid request: CompleteDataSubjectRequest,
    ): DataSubjectMutationResponse =
        requests
            .complete(MemberCaller.tenant(), requestId, checkNotNull(request.outcomeCode))
            .toMutationResponse()

    /** Refuse a data-subject request. */
    @PostMapping("/{request_id}/refuse")
    @PreAuthorize("hasAuthority('${MemberPermissions.REQUEST_MANAGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Refuse a data-subject request",
        description =
            "Refuses an open request with a reason. Requires `data_subject_request.manage`.",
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
        ApiResponse(responseCode = "200", description = "Refused"),
        ApiResponse(
            responseCode = "404",
            description = "No request has this id",
        ),
        ApiResponse(
            responseCode = "409",
            description = "Answered already",
        ),
        ApiResponse(
            responseCode = "422",
            description = "No reason",
        ),
    )
    fun refuse(
        @PathVariable("request_id") requestId: UUID,
        @RequestBody @Valid request: RefuseDataSubjectRequest,
    ): DataSubjectMutationResponse =
        requests
            .refuse(
                RefuseDataSubjectRequestCommand(
                    MemberCaller.tenant(),
                    requestId,
                    checkNotNull(request.reason),
                ),
            ).toMutationResponse()

    /** Approve an erasure. */
    @PostMapping("/{request_id}/approve-erasure")
    @PreAuthorize("hasAuthority('${MemberPermissions.REQUEST_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve an erasure",
        description =
            "A second person approves an open ERASURE request and the member's personal " +
                "data is pseudonymised at once; financial records stay. It cannot be undone, " +
                "so the approver retypes the member number shown by the request's `subject` " +
                "(the name for an applicant without one) as `confirmation`. A current " +
                "member, an " +
                "application in progress and a former member within the retention period are " +
                "refused. Requires `data_subject_request.approve`.",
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
        ApiResponse(responseCode = "200", description = "Erased"),
        ApiResponse(
            responseCode = "404",
            description = "No request has this id",
        ),
        ApiResponse(
            responseCode = "403",
            description = "The approver recorded the request",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The member may not be erased",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The confirmation does not match the member",
        ),
    )
    fun approveErasure(
        @PathVariable("request_id") requestId: UUID,
        @RequestBody @Valid request: ApproveErasureRequest,
    ): DataSubjectMutationResponse =
        erasures
            .approve(MemberCaller.tenant(), requestId, checkNotNull(request.confirmation))
            .toMutationResponse()
}
