package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.shares.adapter.inbound.web.dto.ShareStatementResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.shares.application.query.ShareStatementQuery
import com.finaxis.platform.shares.application.query.ShareStatementQueryService
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * The statement of a share account (#439). It carries no `@PreAuthorize`: the target-aware
 * `@GatedRead` service method is its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.SHARE_ACCOUNTS, version = ApiPaths.VERSION)
@Tag(name = "Share accounts", description = "Members' share accounts and movements (#554)")
@SecurityRequirement(name = "bearer-key")
class ShareStatementController(
    private val statements: ShareStatementQueryService,
) {
    /** One page of an account's statement. */
    @GetMapping("/{share_account_id}/statement")
    @Operation(
        summary = "Read a share account's statement",
        description =
            "The movements dated from `from` to `to` (dd-MM-yyyy, at most 366 days), oldest " +
                "first, with the balance before the page, after each movement and after the " +
                "page. `cursor` is the `next_cursor` of the previous page, sealed for this " +
                "caller, account and window; send it back unchanged with the same dates. A " +
                "walk that a payment dated behind it has outrun is refused: start again from " +
                "the first page. Requires `share_account.view` at the account's branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Statement page"),
        ApiResponse(
            responseCode = "400",
            description = "A date or an id is malformed, or the size is out of range",
        ),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The window is reversed or over 366 days, or the cursor is invalid, expired or " +
                    "stale",
        ),
    )
    @Suppress("LongParameterList") // One parameter per parameter of the route.
    fun statement(
        @PathVariable("share_account_id") accountId: UUID,
        @Parameter(description = "First day, dd-MM-yyyy.", example = "01-01-2027")
        @RequestParam
        from: String,
        @Parameter(description = "Last day, dd-MM-yyyy.", example = "31-12-2027")
        @RequestParam
        to: String,
        @Parameter(description = "The `next_cursor` of the previous page; omit for the first.")
        @RequestParam(required = false)
        cursor: String?,
        @RequestParam(required = false) size: Int?,
    ): ShareStatementResponse {
        val query =
            ShareStatementQuery(
                from = parseShareQueryDate(from, "from"),
                to = parseShareQueryDate(to, "to"),
                pageToken = cursor?.takeIf { it.isNotEmpty() },
                pageSize = size,
            )
        return statements.statement(ShareCaller.tenant(), accountId, query).toResponse()
    }
}
