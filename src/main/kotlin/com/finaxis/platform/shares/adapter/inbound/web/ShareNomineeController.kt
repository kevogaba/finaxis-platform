package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.shares.adapter.inbound.web.dto.ShareNomineeDivisionResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.shares.application.query.ShareNomineeQueryService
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
 * What each nominee of a dead member is to receive (#561). It carries no `@PreAuthorize`: the
 * target-aware `@GatedRead` service method is its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.SHARE_ACCOUNTS, version = ApiPaths.VERSION)
@Tag(name = "Share accounts", description = "Members' share accounts and movements (#554)")
@SecurityRequirement(name = "bearer-key")
class ShareNomineeController(
    private val nominees: ShareNomineeQueryService,
) {
    /** The part of each nominee in one account. */
    @GetMapping("/{share_account_id}/nominee-parts")
    @Operation(
        summary = "Work out what each nominee receives",
        description =
            "For a member whose death is recorded and whose exit is under way: what each nominee " +
                "is to receive of the account, by the percentages the member named. Ask for one " +
                "transfer for each. The parts stay the same while the transfers are made. " +
                "Nominees are named by id only. Requires `share_account.view` at the account's " +
                "branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The parts"),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The member has no exit under way because of their death",
        ),
    )
    fun parts(
        @PathVariable("share_account_id") accountId: UUID,
    ): ShareNomineeDivisionResponse =
        nominees.division(ShareCaller.tenant(), accountId).toResponse()
}
