package com.finaxis.platform.regulatory.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.regulatory.adapter.inbound.web.dto.RegulatoryProfileResponse
import com.finaxis.platform.regulatory.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.regulatory.application.query.RegulatoryProfileQueryService
import com.finaxis.platform.regulatory.domain.RegulatoryPermissions
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * The caller's tenant's regulatory profile (#513, ADR 0060 W2, W7; row 18). It is tenant context
 * only: the organisation is the caller's active one, never a parameter, so another tenant's
 * profile cannot be named.
 *
 * The handler needs `regulatory_policy.view` tenant-wide, checked by [RegulatoryProfileQueryService]
 * (the route names the authority too), and calls only that service's `@GatedRead` method. A tenant
 * with no binding in force on its business date is refused with 409, not answered with nulls.
 */
@RestController
@RequestMapping(ApiPaths.Routes.TENANT_REGULATORY_PROFILE, version = ApiPaths.VERSION)
@Tag(name = "Tenant Regulatory Profile", description = "The tenant's regulatory profile (#513)")
@SecurityRequirement(name = "bearer-key")
class TenantRegulatoryProfileController(
    private val profiles: RegulatoryProfileQueryService,
    private val codec: ApiJsonCodec,
) {
    /** Reads the caller's tenant's regulatory profile, under `regulatory_policy.view`. */
    @GetMapping
    @PreAuthorize("hasAuthority('${RegulatoryPermissions.POLICY_VIEW}')")
    @Operation(
        summary = "Read the tenant's regulatory profile",
        description =
            "Returns the market and the pack bound to the tenant on its business date, the " +
                "version in force, the languages the tenant may present in with its default, and " +
                "the cited parameters of that version. `version.effective_to` is the in-force " +
                "version's last day and may be set by an approved successor version. No pending " +
                "change is shown. Requires `regulatory_policy.view` tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "The regulatory profile of the caller's tenant",
            content = [Content(schema = Schema(implementation = RegulatoryProfileResponse::class))],
        ),
        ApiResponse(
            responseCode = "403",
            description = "A platform-context token is refused (tenant_context_required)",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The tenant has no binding in force on its business date, or its pack has no " +
                    "version in force (`regulatory.binding_missing`, " +
                    "`regulatory.pack_version_missing`)",
        ),
    )
    fun profile(): RegulatoryProfileResponse {
        val caller = RegulatoryCaller.tenant()
        return profiles.profile(caller.actorId, caller.organisationId).toResponse(codec)
    }
}
