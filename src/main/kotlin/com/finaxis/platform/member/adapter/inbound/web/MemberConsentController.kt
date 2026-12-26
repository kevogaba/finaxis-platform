package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.ConsentRecordedResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberConsentsResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.RecordConsentRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.privacy.MemberConsentService
import com.finaxis.platform.member.application.privacy.RecordConsentCommand
import com.finaxis.platform.member.application.query.MemberConsentQueryService
import com.finaxis.platform.member.application.query.MemberPeopleQueryService
import com.finaxis.platform.member.domain.MemberPermissions
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * A member's consents (#542). The read carries no `@PreAuthorize`: the target-aware
 * [MemberConsentQueryService] is its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBERS, version = ApiPaths.VERSION)
@Tag(name = "Members", description = "The SACCO member register (#532)")
@SecurityRequirement(name = "bearer-key")
@Validated
class MemberConsentController(
    private val consents: MemberConsentService,
    private val reads: MemberConsentQueryService,
    private val people: MemberPeopleQueryService,
) {
    /** Records a consent, a refusal or a withdrawal. */
    @PostMapping("/{member_id}/consents")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('${MemberPermissions.CONSENT_RECORD}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Record a member's consent",
        description =
            "Appends one entry; nothing is ever changed. `granted` false records a refusal or " +
                "a withdrawal. Withdrawing a consent in force stops the optional use at once " +
                "and opens a case for the data protection officer; membership is unaffected. " +
                "Only a MARKETING consent names a channel. Requires `member_consent.record` at " +
                "the home branch.",
        parameters = [
            Parameter(
                name = "Idempotency-Key",
                description = "Optional UUID; the server generates one when omitted.",
                `in` = ParameterIn.HEADER,
                schema = Schema(type = "string", format = "uuid"),
            ),
        ],
    )
    @ApiResponses(
        ApiResponse(responseCode = "201", description = "Recorded"),
        ApiResponse(
            responseCode = "404",
            description = "No member has this id; answered only to a tenant-wide holder.",
        ),
        ApiResponse(responseCode = "409", description = "The member is erased"),
        ApiResponse(
            responseCode = "422",
            description = "A channel on another purpose, or a wording version that is not a code",
        ),
    )
    fun record(
        @PathVariable("member_id") memberId: UUID,
        @RequestBody @Valid request: RecordConsentRequest,
    ): ConsentRecordedResponse =
        ConsentRecordedResponse(
            consents.record(
                RecordConsentCommand(
                    actor = MemberCaller.tenant(),
                    memberId = memberId,
                    purpose = checkNotNull(request.purpose),
                    channel = request.channel,
                    granted = checkNotNull(request.granted),
                    method = checkNotNull(request.method),
                    wordingVersion = checkNotNull(request.wordingVersion),
                ),
            ),
        )

    /** Reads a member's consents. */
    @GetMapping("/{member_id}/consents")
    @Operation(
        summary = "Read a member's consents",
        description =
            "The latest entry per purpose and channel, and the history newest first. No entry " +
                "means no consent. Requires `member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The consents"),
        ApiResponse(
            responseCode = "404",
            description = "No member has this id; answered only to a tenant-wide holder.",
        ),
    )
    fun list(
        @PathVariable("member_id") memberId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): MemberConsentsResponse {
        val view = reads.consents(MemberCaller.tenant(), memberId, page, size)
        return MemberConsentsResponse(
            memberId = memberId,
            currentWordings = view.currentWordings,
            current = people.name(view.current.map { it.toResponse() }),
            history =
                apiPageOf(
                    items = people.name(view.history.items.map { it.toResponse() }),
                    number = page,
                    size = size,
                    totalItems = view.history.totalItems,
                ),
        )
    }
}
