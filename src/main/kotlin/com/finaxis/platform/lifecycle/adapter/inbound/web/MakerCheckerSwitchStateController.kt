package com.finaxis.platform.lifecycle.adapter.inbound.web

import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.SwitchStateResponse
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.SwitchStatesResponse
import com.finaxis.platform.lifecycle.application.makerchecker.MakerCheckerSwitchQueryService
import com.finaxis.platform.lifecycle.domain.MakerCheckerSwitchPermissions
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** Which decisions of the tenant need a second person (ADR 0066), for every active member. */
@RestController
@RequestMapping(ApiPaths.Routes.MAKER_CHECKER_SWITCHES, version = ApiPaths.VERSION)
@Tag(name = "Maker-checker switches", description = "Turning a maker-checker switch off")
@SecurityRequirement(name = "bearer-key")
class MakerCheckerSwitchStateController(
    private val switches: MakerCheckerSwitchQueryService,
) {
    /** Every maker-checker switch and whether it is on. */
    @GetMapping
    @PreAuthorize("hasAuthority('${MakerCheckerSwitchPermissions.READ_STATES}')")
    @Operation(
        summary = "Read which decisions need a second person",
        description =
            "Every maker-checker switch by its setting key, whether or not the tenant ever " +
                "stored it. While `second_person_required` is true, whoever made a request may " +
                "not decide it. The switches are a fixed set, so the answer is not paged. " +
                "Every active member may read it; it needs no `settings.view`.",
    )
    @ApiResponses(ApiResponse(responseCode = "200", description = "The switches"))
    fun states(): SwitchStatesResponse =
        SwitchStatesResponse(
            switches.states(CallerContextResolver.getTenantCaller()).map {
                SwitchStateResponse(it.settingKey, it.secondPersonRequired)
            },
        )
}
