package com.finaxis.platform.regulatory.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.regulatory.adapter.inbound.web.dto.AmendPackVersionRequest
import com.finaxis.platform.regulatory.adapter.inbound.web.dto.ProposePackVersionRequest
import com.finaxis.platform.regulatory.adapter.inbound.web.dto.RegulatoryPackVersionResponse
import com.finaxis.platform.regulatory.adapter.inbound.web.dto.RegulatoryReasonRequest
import com.finaxis.platform.regulatory.adapter.inbound.web.dto.toProposed
import com.finaxis.platform.regulatory.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.regulatory.application.packs.AmendPackVersionCommand
import com.finaxis.platform.regulatory.application.packs.ApprovePackVersionCommand
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.application.packs.ProposePackVersionCommand
import com.finaxis.platform.regulatory.application.packs.RejectPackVersionCommand
import com.finaxis.platform.regulatory.application.packs.ReturnPackVersionCommand
import com.finaxis.platform.regulatory.application.packs.SubmitPackVersionCommand
import com.finaxis.platform.regulatory.application.packs.WithdrawPackVersionCommand
import com.finaxis.platform.regulatory.domain.RegulatoryPermissions
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.net.URI
import java.util.UUID

/**
 * The seven acts on a pack's versions, as writes (#513, ADR 0060 W1, W2; rows 6-12). The maker
 * acts (propose, amend, submit, withdraw) need `regulatory_pack.propose`; the checker acts (return,
 * reject, approve) need `regulatory_pack.approve`. Each mutation's `@PreAuthorize` names only that
 * code: the service checks the view it implies, the author and checker rules, and the pack.
 *
 * Every route is nested under its pack, and the service refuses a version of another pack with a
 * 404 (decision D). Every route is an idempotent mutation in the platform scope, in the default
 * transaction (decision F); the handlers call one service each and map the version back.
 */
@RestController
@RequestMapping(
    ApiPaths.Routes.PLATFORM_REGULATORY_PACKS + "/{pack_id}/versions",
    version = ApiPaths.VERSION,
)
@Tag(name = "Platform Regulatory Pack Versions", description = "Pack-version acts (#513)")
@SecurityRequirement(name = "bearer-key")
@Validated
class PlatformRegulatoryPackVersionController(
    private val proposals: PackVersionProposalService,
    private val decisions: PackVersionDecisionService,
    private val codec: ApiJsonCodec,
) {
    /** Proposes a `DRAFT` version of the pack at the next number, under the propose authority. */
    @PostMapping
    @PreAuthorize("hasAuthority('${RegulatoryPermissions.PACK_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.PLATFORM)
    @Operation(
        summary = "Propose a pack version",
        description =
            "Creates a DRAFT version of the pack with its complete parameter set, at revision 1, " +
                "effective from a date in the future. The caller is its author. Requires " +
                "`regulatory_pack.propose` and `regulatory_pack.view` in the platform " +
                "organisation.",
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
        ApiResponse(
            responseCode = "201",
            description = "Version proposed; Location is the version's URL",
            content = [
                Content(schema = Schema(implementation = RegulatoryPackVersionResponse::class)),
            ],
        ),
        ApiResponse(responseCode = "404", description = "The pack does not exist"),
        ApiResponse(
            responseCode = "409",
            description =
                "The pack is retired, a version is in preparation, or the number is taken",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The effective date is not in the future or not after the latest approved " +
                    "version, a parameter is not in the catalogue, or a value is malformed",
        ),
    )
    fun propose(
        @PathVariable("pack_id") packId: UUID,
        @RequestBody @Valid request: ProposePackVersionRequest,
    ): ResponseEntity<RegulatoryPackVersionResponse> {
        val version =
            proposals.propose(
                ProposePackVersionCommand(
                    actorId = RegulatoryCaller.platformActorId(),
                    packId = packId,
                    effectiveFrom = checkNotNull(request.effectiveFrom),
                    changeSummary = checkNotNull(request.changeSummary),
                    parameters = checkNotNull(request.parameters).map { it.toProposed(codec) },
                ),
            )
        return ResponseEntity
            .created(URI("${ApiPaths.PLATFORM_REGULATORY_PACKS}/$packId/versions/${version.id}"))
            .body(version.toResponse())
    }

    /** Replaces the parameters of a `DRAFT` version with a new revision (decision Q). */
    @PatchMapping("/{version_id}")
    @PreAuthorize("hasAuthority('${RegulatoryPermissions.PACK_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.PLATFORM)
    @Operation(
        summary = "Amend a draft pack version",
        description =
            "Replaces the complete parameter set of a DRAFT version, its author's own, with a " +
                "new revision. An unchanged set answers the version unchanged. Requires " +
                "`regulatory_pack.propose` and `regulatory_pack.view` in the platform " +
                "organisation.",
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
        ApiResponse(
            responseCode = "200",
            description = "The version after the act",
            content = [
                Content(schema = Schema(implementation = RegulatoryPackVersionResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "The caller is not the version's author",
        ),
        ApiResponse(responseCode = "404", description = "The version does not exist in the pack"),
        ApiResponse(
            responseCode = "409",
            description = "The version is not a DRAFT, or the pack is retired",
        ),
        ApiResponse(
            responseCode = "422",
            description = "A parameter is not in the catalogue, or a value is malformed",
        ),
    )
    fun amend(
        @PathVariable("pack_id") packId: UUID,
        @PathVariable("version_id") versionId: UUID,
        @RequestBody @Valid request: AmendPackVersionRequest,
    ): RegulatoryPackVersionResponse =
        proposals
            .amend(
                AmendPackVersionCommand(
                    actorId = RegulatoryCaller.platformActorId(),
                    versionId = versionId,
                    parameters = checkNotNull(request.parameters).map { it.toProposed(codec) },
                    packId = packId,
                ),
            ).toResponse()

    /** Submits a `DRAFT` version for a checker, recording its content digest. */
    @PostMapping("/{version_id}/submit")
    @PreAuthorize("hasAuthority('${RegulatoryPermissions.PACK_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.PLATFORM)
    @Operation(
        summary = "Submit a pack version",
        description =
            "Moves a DRAFT version to PENDING_APPROVAL and records its content digest. Requires " +
                "`regulatory_pack.propose` and `regulatory_pack.view` in the platform " +
                "organisation.",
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
        ApiResponse(
            responseCode = "200",
            description = "The version after the act",
            content = [
                Content(schema = Schema(implementation = RegulatoryPackVersionResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "The caller is not the version's author",
        ),
        ApiResponse(responseCode = "404", description = "The version does not exist in the pack"),
        ApiResponse(
            responseCode = "409",
            description = "The version is not a DRAFT, or the pack is retired",
        ),
        ApiResponse(
            responseCode = "422",
            description = "A stored parameter no longer passes the catalogue",
        ),
    )
    fun submit(
        @PathVariable("pack_id") packId: UUID,
        @PathVariable("version_id") versionId: UUID,
    ): RegulatoryPackVersionResponse =
        proposals
            .submit(
                SubmitPackVersionCommand(
                    actorId = RegulatoryCaller.platformActorId(),
                    versionId = versionId,
                    packId = packId,
                ),
            ).toResponse()

    /** Withdraws a `DRAFT` version by its author, with a reason. */
    @PostMapping("/{version_id}/withdraw")
    @PreAuthorize("hasAuthority('${RegulatoryPermissions.PACK_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.PLATFORM)
    @Operation(
        summary = "Withdraw a draft pack version",
        description =
            "Cancels a DRAFT version by its author, with a reason kept in its status reason. " +
                "Allowed on a retired pack. Requires `regulatory_pack.propose` and " +
                "`regulatory_pack.view` in the platform organisation.",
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
        ApiResponse(
            responseCode = "200",
            description = "The version after the act",
            content = [
                Content(schema = Schema(implementation = RegulatoryPackVersionResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "The caller is not the version's author",
        ),
        ApiResponse(responseCode = "404", description = "The version does not exist in the pack"),
        ApiResponse(
            responseCode = "409",
            description = "The version is not a DRAFT",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing, blank or longer than 500 characters",
        ),
    )
    fun withdraw(
        @PathVariable("pack_id") packId: UUID,
        @PathVariable("version_id") versionId: UUID,
        @RequestBody(required = false) @Valid request: RegulatoryReasonRequest?,
    ): RegulatoryPackVersionResponse =
        proposals
            .withdraw(
                WithdrawPackVersionCommand(
                    actorId = RegulatoryCaller.platformActorId(),
                    versionId = versionId,
                    reason = request?.reason.orEmpty(),
                    packId = packId,
                ),
            ).toResponse()

    /** Returns a `PENDING_APPROVAL` version to its author with the checker's reason. */
    @PostMapping("/{version_id}/return")
    @PreAuthorize("hasAuthority('${RegulatoryPermissions.PACK_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.PLATFORM)
    @Operation(
        summary = "Return a pack version to its author",
        description =
            "Moves a PENDING_APPROVAL version back to DRAFT with the checker's reason, clearing " +
                "its digest and submission. Requires `regulatory_pack.approve` and " +
                "`regulatory_pack.view` in the platform organisation.",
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
        ApiResponse(
            responseCode = "200",
            description = "The version after the act",
            content = [
                Content(schema = Schema(implementation = RegulatoryPackVersionResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "The caller is the version's author or submitter",
        ),
        ApiResponse(responseCode = "404", description = "The version does not exist in the pack"),
        ApiResponse(
            responseCode = "409",
            description = "The version is not PENDING_APPROVAL",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing, blank or longer than 500 characters",
        ),
    )
    fun returnToDraft(
        @PathVariable("pack_id") packId: UUID,
        @PathVariable("version_id") versionId: UUID,
        @RequestBody(required = false) @Valid request: RegulatoryReasonRequest?,
    ): RegulatoryPackVersionResponse =
        decisions
            .returnToDraft(
                ReturnPackVersionCommand(
                    actorId = RegulatoryCaller.platformActorId(),
                    versionId = versionId,
                    reason = request?.reason.orEmpty(),
                    packId = packId,
                ),
            ).toResponse()

    /** Rejects a `PENDING_APPROVAL` version with the checker's reason. */
    @PostMapping("/{version_id}/reject")
    @PreAuthorize("hasAuthority('${RegulatoryPermissions.PACK_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.PLATFORM)
    @Operation(
        summary = "Reject a pack version",
        description =
            "Rejects a PENDING_APPROVAL version with the checker's reason; the version is final. " +
                "Requires `regulatory_pack.approve` and `regulatory_pack.view` in the platform " +
                "organisation.",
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
        ApiResponse(
            responseCode = "200",
            description = "The version after the act",
            content = [
                Content(schema = Schema(implementation = RegulatoryPackVersionResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "The caller is the version's author or submitter",
        ),
        ApiResponse(responseCode = "404", description = "The version does not exist in the pack"),
        ApiResponse(
            responseCode = "409",
            description = "The version is not PENDING_APPROVAL",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing, blank or longer than 500 characters",
        ),
    )
    fun reject(
        @PathVariable("pack_id") packId: UUID,
        @PathVariable("version_id") versionId: UUID,
        @RequestBody(required = false) @Valid request: RegulatoryReasonRequest?,
    ): RegulatoryPackVersionResponse =
        decisions
            .reject(
                RejectPackVersionCommand(
                    actorId = RegulatoryCaller.platformActorId(),
                    versionId = versionId,
                    reason = request?.reason.orEmpty(),
                    packId = packId,
                ),
            ).toResponse()

    /** Approves a `PENDING_APPROVAL` version and supersedes its predecessor. */
    @PostMapping("/{version_id}/approve")
    @PreAuthorize("hasAuthority('${RegulatoryPermissions.PACK_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.PLATFORM)
    @Operation(
        summary = "Approve a pack version",
        description =
            "Approves a PENDING_APPROVAL version, which comes into force and supersedes its " +
                "predecessor. Requires `regulatory_pack.approve` and `regulatory_pack.view` in " +
                "the platform organisation.",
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
        ApiResponse(
            responseCode = "200",
            description = "The version after the act",
            content = [
                Content(schema = Schema(implementation = RegulatoryPackVersionResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "The caller is the version's author or submitter",
        ),
        ApiResponse(responseCode = "404", description = "The version does not exist in the pack"),
        ApiResponse(
            responseCode = "409",
            description =
                "The version is not PENDING_APPROVAL, the content changed since submission, or " +
                    "the dates overlap a version in force",
        ),
    )
    fun approve(
        @PathVariable("pack_id") packId: UUID,
        @PathVariable("version_id") versionId: UUID,
    ): RegulatoryPackVersionResponse =
        decisions
            .approve(
                ApprovePackVersionCommand(
                    actorId = RegulatoryCaller.platformActorId(),
                    versionId = versionId,
                    packId = packId,
                ),
            ).toResponse()
}
