package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.adapter.inbound.web.dto.QueuedMemberExitResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.query.MemberExitQueryService
import com.finaxis.platform.member.application.query.MemberExitQueueFilter
import com.finaxis.platform.member.application.query.MemberPeopleQueryService
import com.finaxis.platform.member.domain.MemberExitStatus
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/** The tenant's waiting list of exits. The target-aware service is its only gate. */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBER_EXITS, version = ApiPaths.VERSION)
@Tag(name = "Members", description = "The SACCO member register (#532)")
@SecurityRequirement(name = "bearer-key")
class MemberExitQueueController(
    private val reads: MemberExitQueryService,
    private val people: MemberPeopleQueryService,
) {
    /** Lists exits, earliest effective date first. */
    @GetMapping
    @Operation(
        summary = "List member exits",
        description =
            "Exits in one status (`REQUESTED` when omitted), earliest effective date first, " +
                "without free text. `withdrawal_pending=true` lists those whose cancellation " +
                "waits for a second person. A branch-scoped holder sees those of its branches' " +
                "members. Requires `member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Exit page"),
        ApiResponse(
            responseCode = "400",
            description = "An unknown status or kind, or an invalid page",
        ),
    )
    fun list(
        @RequestParam(required = false) status: String?,
        @RequestParam(required = false) kind: String?,
        @RequestParam("withdrawal_pending", required = false) withdrawalPending: Boolean?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<QueuedMemberExitResponse> {
        val result =
            reads.queue(
                MemberCaller.tenant(),
                MemberExitQueueFilter(
                    status = parse(status, "status") ?: MemberExitStatus.REQUESTED,
                    kind = parse<MemberExitKind>(kind, "kind"),
                    withdrawalPending = withdrawalPending,
                ),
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
