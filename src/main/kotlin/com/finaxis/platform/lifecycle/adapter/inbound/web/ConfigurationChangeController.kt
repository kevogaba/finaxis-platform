package com.finaxis.platform.lifecycle.adapter.inbound.web

import com.finaxis.platform.common.audit.ConfigurationChangeEntry
import com.finaxis.platform.common.audit.ConfigurationChangeFilter
import com.finaxis.platform.common.audit.ConfigurationChangeQueryService
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.ConfigurationChangeResponse
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID

/** REST controller for the tenant configuration change log (#504, ADR 0060 D9), read-only. */
@RestController
@RequestMapping(ApiPaths.Routes.CONFIGURATION_CHANGES, version = ApiPaths.VERSION)
@Tag(name = "Configuration Changes", description = "Tenant configuration change log")
@SecurityRequirement(name = "bearer-key")
@Validated
class ConfigurationChangeController(
    private val queryService: ConfigurationChangeQueryService,
) {
    /** Searches the active tenant's configuration change log, newest first. */
    @GetMapping
    @PreAuthorize("hasAuthority('config_change.view')")
    @Operation(
        summary = "Search configuration changes",
        description =
            "Lists the configuration changes of the active tenant organisation, newest first, " +
                "one row per changed column. Filters combine with AND; occurred_from is " +
                "inclusive and occurred_to exclusive. A sensitive value is served as the mask " +
                "with value_masked set. Requires config_change.view.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Configuration change page, newest first",
        ),
        ApiResponse(
            responseCode = "400",
            description =
                "Invalid page or filter: occurred_to before occurred_from, or an entity_type " +
                    "that is not an identifier",
        ),
    )
    // One @RequestParam per query-string filter; a parameter object would change the API.
    @Suppress("LongParameterList")
    fun searchConfigurationChanges(
        @Parameter(description = "Inclusive lower bound on occurred_at")
        @RequestParam(required = false, name = "occurred_from") occurredFrom: Instant?,
        @Parameter(description = "Exclusive upper bound on occurred_at")
        @RequestParam(required = false, name = "occurred_to") occurredTo: Instant?,
        @Parameter(description = "The entity type, an identifier such as POSTING_RULE")
        @RequestParam(required = false, name = "entity_type") entityType: String?,
        @Parameter(description = "The entity's id")
        @RequestParam(required = false, name = "entity_id") entityId: UUID?,
        @Parameter(description = "The user who made the change")
        @RequestParam(required = false, name = "actor_id") actorId: UUID?,
        @RequestParam(defaultValue = "0") @Min(0) page: Int,
        @RequestParam(defaultValue = "25") @Min(1) @Max(MAXIMUM_PAGE_SIZE) size: Int,
    ): ApiPage<ConfigurationChangeResponse> {
        val caller = CallerContextResolver.getTenantCaller()
        val result =
            queryService.search(
                filter =
                    ConfigurationChangeFilter(
                        organisationId = caller.activeOrganisationId,
                        occurredFrom = occurredFrom,
                        occurredTo = occurredTo,
                        entityType = entityType,
                        entityId = entityId,
                        actorUserId = actorId,
                        page = page,
                        size = size,
                    ),
                actorId = caller.actorId,
            )
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    private fun ConfigurationChangeEntry.toResponse() =
        ConfigurationChangeResponse(
            id = id,
            occurredAt = occurredAt,
            actorType = actorType,
            actorUserId = actorUserId,
            approvedBy = approvedBy,
            branchId = branchId,
            module = module,
            entityType = entityType,
            entityId = entityId,
            tableAffected = tableAffected,
            columnAffected = columnAffected,
            changeKind = changeKind.name,
            oldValueJson = oldValueJson,
            newValueJson = newValueJson,
            valueMasked = valueMasked,
            requestId = requestId,
        )

    private companion object {
        const val MAXIMUM_PAGE_SIZE = 100L
    }
}
