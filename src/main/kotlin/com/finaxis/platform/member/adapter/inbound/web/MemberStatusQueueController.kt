package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.QueuedMemberStatusRequestResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.query.MemberPeopleQueryService
import com.finaxis.platform.member.application.query.MemberStatusRequestQueryService
import com.finaxis.platform.member.domain.MemberStatusChangeKind
import com.finaxis.platform.member.domain.MemberStatusRequestStatus
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/** The tenant's waiting list of status changes. The target-aware service is its only gate. */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBER_STATUS_REQUESTS, version = ApiPaths.VERSION)
@Tag(name = "Members", description = "The SACCO member register (#532)")
@SecurityRequirement(name = "bearer-key")
class MemberStatusQueueController(
    private val reads: MemberStatusRequestQueryService,
    private val people: MemberPeopleQueryService,
) {
    /** Lists status changes, oldest first. */
    @GetMapping
    @Operation(
        summary = "List member status changes",
        description =
            "Changes in one status (`PENDING` when omitted), oldest first, without reasons. A " +
                "branch-scoped holder sees those of its branches' members. Requires " +
                "`member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Status change page"),
        ApiResponse(
            responseCode = "400",
            description = "An unknown status or kind, or an invalid page",
        ),
    )
    fun list(
        @RequestParam(required = false) status: String?,
        @RequestParam(required = false) kind: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<QueuedMemberStatusRequestResponse> {
        val result =
            reads.queue(
                MemberCaller.tenant(),
                parse(status, "status") ?: MemberStatusRequestStatus.PENDING,
                parse<MemberStatusChangeKind>(kind, "kind"),
                page,
                size,
            )
        return apiPageOf(
            items = people.name(result.items.map { it.toResponse() }),
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    private inline fun <reified T : Enum<T>> parse(
        raw: String?,
        name: String,
    ): T? {
        if (raw.isNullOrEmpty()) return null
        return enumValues<T>().firstOrNull { it.name == raw }
            ?: throw InvalidRequestException(
                "invalid_parameter",
                "The $name parameter is not one the list takes.",
            )
    }
}
