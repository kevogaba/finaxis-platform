package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.QueuedAcknowledgementResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.query.AcknowledgementQueryService
import com.finaxis.platform.member.application.query.MemberPeopleQueryService
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/** The signed forms waiting for a second person. The target-aware service is its only gate. */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBER_ACKNOWLEDGEMENTS, version = ApiPaths.VERSION)
@Tag(name = "Members", description = "The SACCO member register (#532)")
@SecurityRequirement(name = "bearer-key")
class AcknowledgementQueueController(
    private val reads: AcknowledgementQueryService,
    private val people: MemberPeopleQueryService,
) {
    /** Lists the signed forms waiting, oldest first. */
    @GetMapping
    @Operation(
        summary = "List signed forms waiting for a second person",
        description =
            "Pending, unexpired requests whose form was uploaded and not yet confirmed, oldest " +
                "upload first. A branch-scoped holder sees those of its branches' members. " +
                "Requires `member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Request page"),
        ApiResponse(responseCode = "400", description = "An invalid page"),
    )
    fun list(
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<QueuedAcknowledgementResponse> {
        val result = reads.waiting(MemberCaller.tenant(), page, size)
        return apiPageOf(
            items = people.name(result.items.map { it.toResponse() }),
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }
}
