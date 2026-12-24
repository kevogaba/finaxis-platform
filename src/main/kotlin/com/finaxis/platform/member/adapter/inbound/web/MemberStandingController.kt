package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberStandingResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.query.MemberStandingQueryService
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
 * A member's standing (ADR 0062 D10). The read carries no `@PreAuthorize`: the target-aware
 * [MemberStandingQueryService] is its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBERS, version = ApiPaths.VERSION)
@Tag(name = "Members", description = "The SACCO member register (#532)")
@SecurityRequirement(name = "bearer-key")
class MemberStandingController(
    private val standings: MemberStandingQueryService,
) {
    /** Reads a member's standing on the current business date. */
    @GetMapping("/{member_id}/standing")
    @Operation(
        summary = "Read a member's standing",
        description =
            "Returns the status, whether KYC is current on the business date, the restrictions " +
                "a product applies and, for a JOINT, GROUP or CORPORATE member, the mandate. " +
                "KYC is not current from the day after an identity number or an identity, " +
                "registration or mandate document expires. `kyc_due_on` is null while no " +
                "review is scheduled. Requires `member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The standing"),
        ApiResponse(
            responseCode = "404",
            description =
                "No member has this id; answered only to a holder of the view tenant-wide. Any " +
                    "other caller gets the 403 for an unknown or invisible member.",
        ),
    )
    fun standing(
        @PathVariable("member_id") memberId: UUID,
    ): MemberStandingResponse = standings.standing(MemberCaller.tenant(), memberId).toResponse()
}
