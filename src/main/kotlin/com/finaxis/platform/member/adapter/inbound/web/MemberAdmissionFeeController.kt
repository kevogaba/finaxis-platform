package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberAdmissionFeeResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.query.MemberAdmissionFeeQueryService
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * A member's entrance fee (#544). The read carries no `@PreAuthorize`: the target-aware
 * [MemberAdmissionFeeQueryService] is its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBERS, version = ApiPaths.VERSION)
@Tag(name = "Members", description = "The SACCO member register (#532)")
@SecurityRequirement(name = "bearer-key")
class MemberAdmissionFeeController(
    private val fees: MemberAdmissionFeeQueryService,
) {
    /** Reads what a member is, or was, charged to join. */
    @GetMapping("/{member_id}/admission-fee")
    @Operation(
        summary = "Read a member's entrance fee",
        description =
            "`state` is `NONE`, `DUE`, `POSTED` (with its `journal`) or `UNKNOWN` (see " +
                "`problems`). The fee is the one of the by-laws the application was submitted " +
                "under, or of those in force while it is a draft. `problems` holds the codes " +
                "that would refuse admission and that the member register can see; a missing " +
                "posting rule, account or period is answered at admission. Requires " +
                "`member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The fee"),
        ApiResponse(
            responseCode = "404",
            description =
                "No member has this id; answered only to a holder of the view tenant-wide. Any " +
                    "other caller gets the 403 for an unknown or invisible member.",
        ),
    )
    fun admissionFee(
        @PathVariable("member_id") memberId: UUID,
    ): MemberAdmissionFeeResponse = fees.fee(MemberCaller.tenant(), memberId).toResponse()
}
