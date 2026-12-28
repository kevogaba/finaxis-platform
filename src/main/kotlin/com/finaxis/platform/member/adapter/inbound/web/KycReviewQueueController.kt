package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ApiDateFormats
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.QueuedKycReviewResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.query.KycReviewQueryService
import com.finaxis.platform.member.application.query.KycWorkListFilter
import com.finaxis.platform.member.application.query.MemberPeopleQueryService
import com.finaxis.platform.member.domain.KycReviewStatus
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDate
import java.time.format.DateTimeParseException

/** The tenant's KYC reviews to be done. The target-aware service is its only gate. */
@RestController
@RequestMapping(ApiPaths.Routes.KYC_REVIEWS, version = ApiPaths.VERSION)
@Tag(name = "Members", description = "The SACCO member register (#532)")
@SecurityRequirement(name = "bearer-key")
class KycReviewQueueController(
    private val reads: KycReviewQueryService,
    private val people: MemberPeopleQueryService,
) {
    /** Lists open KYC reviews, earliest due first. */
    @GetMapping
    @Operation(
        summary = "List KYC reviews to be done",
        description =
            "Open reviews (`DUE` and `PENDING_APPROVAL`, or the one stated), earliest due " +
                "first. A branch-scoped holder sees those of its branches' members. Requires " +
                "`member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Review page"),
        ApiResponse(
            responseCode = "400",
            description = "A status that is not open, a bad date or flag, or an invalid page",
        ),
        ApiResponse(
            responseCode = "409",
            description = "`overdue` is asked and the organisation has no business date",
        ),
    )
    @Suppress("LongParameterList") // One parameter per query parameter of the route.
    fun list(
        @RequestParam(required = false) status: String?,
        @Parameter(description = "Only reviews due before this date, as dd-MM-yyyy.")
        @RequestParam(name = "due_before", required = false)
        dueBefore: String?,
        @Parameter(description = "Only reviews past their date (true) or not past it (false).")
        @RequestParam(required = false)
        overdue: Boolean?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<QueuedKycReviewResponse> {
        val filter =
            KycWorkListFilter(parseStatuses(status), dueBefore?.let(::parseDate), overdue)
        val result = reads.workList(MemberCaller.tenant(), filter, page, size)
        return apiPageOf(
            items = people.name(result.reviews.items.map { it.toResponse(result.businessDate) }),
            number = page,
            size = size,
            totalItems = result.reviews.totalItems,
        )
    }

    private fun parseStatuses(raw: String?): Set<KycReviewStatus> {
        val open = KycReviewStatus.entries.filter { it.open }
        if (raw.isNullOrEmpty()) return open.toSet()
        return setOf(
            open.firstOrNull { it.name == raw }
                ?: throw InvalidRequestException(
                    "invalid_parameter",
                    "The status parameter is not an open review status.",
                ),
        )
    }

    private fun parseDate(raw: String): LocalDate =
        try {
            LocalDate.parse(raw, ApiDateFormats.DATE)
        } catch (_: DateTimeParseException) {
            throw InvalidRequestException(
                "invalid_parameter",
                "The due_before parameter is not a dd-MM-yyyy date.",
            )
        }
}
