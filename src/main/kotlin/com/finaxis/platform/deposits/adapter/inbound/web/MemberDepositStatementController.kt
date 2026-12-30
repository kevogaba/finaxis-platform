package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.adapter.inbound.web.dto.MemberDepositStatementResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.deposits.application.query.MemberDepositStatementQueryService
import com.finaxis.platform.deposits.application.query.MemberStatementQuery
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
 * All that a member holds, with BOSA deposits and FOSA savings apart (#594). It carries no
 * `@PreAuthorize`: the `@GatedRead` service method is its only gate, and decides which of the two
 * sections the caller gets.
 */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBER_DEPOSIT_STATEMENTS, version = ApiPaths.VERSION)
@Tag(name = "Member deposit statements", description = "All that a member holds (#594)")
@SecurityRequirement(name = "bearer-key")
class MemberDepositStatementController(
    private val statements: MemberDepositStatementQueryService,
) {
    /** The accounts of a member with their balances in a window. */
    @GetMapping("/{member_id}")
    @Operation(
        summary = "Read what a member holds in deposits and savings",
        description =
            "The member's accounts by number, each with its balance before `from` and at the end " +
                "of `to`. `bosa` is there for a caller with `bosa_deposit.view` and `savings` " +
                "for one with `savings.view`; one of the two is required. A branch-scoped " +
                "caller sees the accounts of their branches. `page` and `size` are of each " +
                "section. The movements are on each account's own statement.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The sections the caller may read"),
        ApiResponse(
            responseCode = "400",
            description = "A date or an id is malformed, or the page or size is out of range",
        ),
        ApiResponse(
            responseCode = "404",
            description = "No member has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "422", description = "The window is reversed"),
    )
    @Suppress("LongParameterList") // One parameter per parameter of the route.
    fun statement(
        @PathVariable("member_id") memberId: UUID,
        @Parameter(description = "First day, dd-MM-yyyy.", example = "01-01-2027")
        @RequestParam
        from: String,
        @Parameter(description = "Last day, dd-MM-yyyy.", example = "31-12-2027")
        @RequestParam
        to: String,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): MemberDepositStatementResponse {
        val query =
            MemberStatementQuery(
                from = parseDepositQueryDate(from, "from"),
                to = parseDepositQueryDate(to, "to"),
                page = page,
                size = size,
            )
        return statements.statement(DepositCaller.tenant(), memberId, query).toResponse(query)
    }
}
