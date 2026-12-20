package com.finaxis.platform.regulatory.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.regulatory.adapter.inbound.web.dto.RegulatoryPackResponse
import com.finaxis.platform.regulatory.adapter.inbound.web.dto.RegulatoryPackVersionDetailResponse
import com.finaxis.platform.regulatory.adapter.inbound.web.dto.RegulatoryPackVersionDiffResponse
import com.finaxis.platform.regulatory.adapter.inbound.web.dto.RegulatoryPackVersionResponse
import com.finaxis.platform.regulatory.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.regulatory.application.query.PackFilter
import com.finaxis.platform.regulatory.application.query.RegulatoryPackQueryService
import com.finaxis.platform.regulatory.domain.RegulatoryPackStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPermissions
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * The platform's regulatory packs and their versions, read (#513, ADR 0060 W1, W2; rows 1-5).
 *
 * Every handler needs `regulatory_pack.view` in the platform organisation: the authority is
 * checked at the route, and again by [RegulatoryPackQueryService], which names the missing code.
 * The caller is resolved by [RegulatoryCaller.platformActorId]; a handler calls only a `@GatedRead`
 * method of the query service. Collections are pages; a version and its diff are one resource.
 */
@RestController
@RequestMapping(ApiPaths.Routes.PLATFORM_REGULATORY_PACKS, version = ApiPaths.VERSION)
@Tag(name = "Platform Regulatory Packs", description = "Regulatory market packs (#513)")
@SecurityRequirement(name = "bearer-key")
@Validated
class PlatformRegulatoryPackController(
    private val queries: RegulatoryPackQueryService,
    private val codec: ApiJsonCodec,
) {
    /** Lists one page of packs, filtered by market and status, under `regulatory_pack.view`. */
    @GetMapping
    @PreAuthorize("hasAuthority('${RegulatoryPermissions.PACK_VIEW}')")
    @Operation(
        summary = "List regulatory packs",
        description =
            "Lists the platform's regulatory packs by pack code, filtered by market and status " +
                "and paged. Requires `regulatory_pack.view` in the platform organisation.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Pack page, by pack code",
        ),
        ApiResponse(
            responseCode = "400",
            description =
                "The market code is not two upper-case letters, or the status is unknown",
        ),
    )
    fun listPacks(
        @RequestParam(required = false, name = "market_code") marketCode: String?,
        @RequestParam(required = false) status: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<RegulatoryPackResponse> {
        val actorId = RegulatoryCaller.platformActorId()
        val filter =
            PackFilter(
                marketCode = parseMarketCodeParameter(marketCode),
                status = parseEnumParameter(status, "status", RegulatoryPackStatus.entries),
            )
        val result = queries.listPacks(actorId, filter, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one pack, under `regulatory_pack.view`. */
    @GetMapping("/{pack_id}")
    @PreAuthorize("hasAuthority('${RegulatoryPermissions.PACK_VIEW}')")
    @Operation(
        summary = "Read a regulatory pack",
        description = "Returns one pack. Requires `regulatory_pack.view`.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "The pack",
            content = [Content(schema = Schema(implementation = RegulatoryPackResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "Pack not found"),
    )
    fun getPack(
        @PathVariable("pack_id") packId: UUID,
    ): RegulatoryPackResponse =
        queries.pack(RegulatoryCaller.platformActorId(), packId).toResponse()

    /** Lists one page of a pack's versions, newest first, under `regulatory_pack.view`. */
    @GetMapping("/{pack_id}/versions")
    @PreAuthorize("hasAuthority('${RegulatoryPermissions.PACK_VIEW}')")
    @Operation(
        summary = "List the versions of a pack",
        description =
            "Lists one pack's versions, newest version number first, optionally by status and " +
                "paged. Requires `regulatory_pack.view`.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Version page, newest first",
        ),
        ApiResponse(responseCode = "400", description = "The status is unknown"),
        ApiResponse(responseCode = "404", description = "Pack not found"),
    )
    fun listVersions(
        @PathVariable("pack_id") packId: UUID,
        @RequestParam(required = false) status: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<RegulatoryPackVersionResponse> {
        val actorId = RegulatoryCaller.platformActorId()
        val result =
            queries.versions(
                actorId = actorId,
                packId = packId,
                status = parseEnumParameter(status, "status", RegulatoryPackVersionStatus.entries),
                page = page,
                size = size,
            )
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one version and its parameters at their current revision, under the view. */
    @GetMapping("/{pack_id}/versions/{version_id}")
    @PreAuthorize("hasAuthority('${RegulatoryPermissions.PACK_VIEW}')")
    @Operation(
        summary = "Read a version of a regulatory pack",
        description =
            "Returns one version with its status, its dates, its digest, the actor ids, the " +
                "return, rejection or withdrawal reason, and its parameters at the current " +
                "revision (at most 100, by key). Requires `regulatory_pack.view`.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "The version and its parameters",
            content = [
                Content(
                    schema = Schema(implementation = RegulatoryPackVersionDetailResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Pack not found, or the version is not a version of that pack",
        ),
    )
    fun getVersion(
        @PathVariable("pack_id") packId: UUID,
        @PathVariable("version_id") versionId: UUID,
    ): RegulatoryPackVersionDetailResponse =
        queries
            .version(RegulatoryCaller.platformActorId(), packId, versionId)
            .toResponse(codec)

    /**
     * Compares a version with its baseline, key by key, under `regulatory_pack.view`. Without
     * [against] the baseline is the predecessor; a first version has none (every key is ADDED).
     */
    @GetMapping("/{pack_id}/versions/{version_id}/diff")
    @PreAuthorize("hasAuthority('${RegulatoryPermissions.PACK_VIEW}')")
    @Operation(
        summary = "Compare a version of a regulatory pack with another",
        description =
            "Returns the keys that differ between a version and its baseline, sorted by key, " +
                "each with its value and citation on both sides. Without `against` the " +
                "baseline is the approved or superseded version in force before this one. " +
                "`against` must be a version of the same pack. Requires `regulatory_pack.view`.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "The difference; `against_version_id` is null for a first version",
            content = [
                Content(
                    schema = Schema(implementation = RegulatoryPackVersionDiffResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "Pack not found, or a version (or the `against` version) is not a version of " +
                    "that pack",
        ),
    )
    fun diff(
        @PathVariable("pack_id") packId: UUID,
        @PathVariable("version_id") versionId: UUID,
        @RequestParam(required = false) against: UUID?,
    ): RegulatoryPackVersionDiffResponse =
        queries
            .diff(RegulatoryCaller.platformActorId(), packId, versionId, against)
            .toResponse(codec)
}
