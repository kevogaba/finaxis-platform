package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.QueuedMemberChangeResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.query.MemberChangeQueryService
import com.finaxis.platform.member.application.query.MemberPeopleQueryService
import com.finaxis.platform.member.domain.MemberRevisionStatus
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/** The tenant's queue of member changes. The target-aware service is its only gate. */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBER_CHANGES, version = ApiPaths.VERSION)
@Tag(name = "Members", description = "The SACCO member register (#532)")
@SecurityRequirement(name = "bearer-key")
class MemberChangeQueueController(
    private val reads: MemberChangeQueryService,
    private val people: MemberPeopleQueryService,
) {
    /** Lists changes by status, oldest first. */
    @GetMapping
    @Operation(
        summary = "List member changes",
        description =
            "Changes in one status (`PENDING` when omitted), oldest first, without values. A " +
                "branch-scoped holder sees those of its branches' members. Requires " +
                "`member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Change page"),
        ApiResponse(responseCode = "400", description = "An unknown status or an invalid page"),
    )
    fun list(
        @RequestParam(required = false) status: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<QueuedMemberChangeResponse> {
        val result = reads.queue(MemberCaller.tenant(), parseStatus(status), page, size)
        return apiPageOf(
            items = people.name(result.items.map { it.toResponse() }),
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    private fun parseStatus(raw: String?): MemberRevisionStatus {
        if (raw.isNullOrEmpty()) return MemberRevisionStatus.PENDING
        return MemberRevisionStatus.entries.firstOrNull { it.name == raw }
            ?: throw InvalidRequestException(
                "invalid_parameter",
                "The status parameter is not a change status.",
            )
    }
}
