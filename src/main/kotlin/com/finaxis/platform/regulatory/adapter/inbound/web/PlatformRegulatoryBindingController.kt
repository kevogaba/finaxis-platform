package com.finaxis.platform.regulatory.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.regulatory.adapter.inbound.web.dto.RegulatoryBindingResponse
import com.finaxis.platform.regulatory.adapter.inbound.web.dto.RegulatoryReasonRequest
import com.finaxis.platform.regulatory.adapter.inbound.web.dto.RequestRegulatoryBindingRequest
import com.finaxis.platform.regulatory.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.regulatory.application.bindings.BindingDecisionCommand
import com.finaxis.platform.regulatory.application.bindings.RequestBindingChangeCommand
import com.finaxis.platform.regulatory.application.bindings.TenantBindingChangeService
import com.finaxis.platform.regulatory.application.query.RegulatoryBindingQueryService
import com.finaxis.platform.regulatory.domain.RegulatoryBindingStatus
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
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.net.URI
import java.util.UUID

/**
 * A tenant's regulatory bindings, for the platform (#513, ADR 0060 W2, W3; rows 13-17).
 *
 * The reads need `regulatory_pack.view` in the platform organisation, and each mutation names only
 * its own code: `regulatory_binding.request` to request a binding, `regulatory_binding.approve` to
 * approve or reject one. The services check the rest (the requester is never the checker, the
 * tenant's status and dates, the pack). Every mutation is a platform-scope idempotent mutation in
 * the default transaction (decision F). A mutation answers the binding it wrote, read back through
 * the gated detail by its id (decision J).
 */
@RestController
@RequestMapping(
    ApiPaths.Routes.PLATFORM_TENANT_REGULATORY_BINDINGS,
    version = ApiPaths.VERSION,
)
@Tag(name = "Platform Tenant Regulatory Bindings", description = "Tenant pack bindings (#513)")
@SecurityRequirement(name = "bearer-key")
@Validated
class PlatformRegulatoryBindingController(
    private val changes: TenantBindingChangeService,
    private val queries: RegulatoryBindingQueryService,
) {
    /** Lists one page of a tenant's bindings, newest request first, optionally by status. */
    @GetMapping
    @PreAuthorize("hasAuthority('${RegulatoryPermissions.PACK_VIEW}')")
    @Operation(
        summary = "List a tenant's regulatory bindings",
        description =
            "Lists the bindings of one tenant, newest request first, filtered by status and " +
                "paged. The platform organisation has none. Requires `regulatory_pack.view` in " +
                "the platform organisation.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Binding page, newest request first"),
        ApiResponse(
            responseCode = "400",
            description = "The status is unknown",
        ),
        ApiResponse(
            responseCode = "404",
            description = "The tenant does not exist (regulatory.binding_tenant_not_found)",
        ),
    )
    fun listBindings(
        @PathVariable("tenant_id") tenantId: UUID,
        @RequestParam(required = false) status: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<RegulatoryBindingResponse> {
        val result =
            queries.list(
                actor = RegulatoryCaller.platformActor(),
                organisationId = tenantId,
                status = parseEnumParameter(status, "status", RegulatoryBindingStatus.entries),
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

    /** Reads one of a tenant's bindings, under `regulatory_pack.view`. */
    @GetMapping("/{binding_id}")
    @PreAuthorize("hasAuthority('${RegulatoryPermissions.PACK_VIEW}')")
    @Operation(
        summary = "Read a tenant's regulatory binding",
        description =
            "Returns one binding of the tenant, with its pack's code and the decision it was " +
                "given. Requires `regulatory_pack.view` in the platform organisation.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "The binding",
            content = [Content(schema = Schema(implementation = RegulatoryBindingResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "The tenant or the binding does not exist, or the binding is another tenant's",
        ),
    )
    fun getBinding(
        @PathVariable("tenant_id") tenantId: UUID,
        @PathVariable("binding_id") bindingId: UUID,
    ): RegulatoryBindingResponse =
        queries.get(RegulatoryCaller.platformActor(), tenantId, bindingId).toResponse()

    /** Requests a binding for the tenant: a pack change, or an initial binding. */
    @PostMapping
    @PreAuthorize("hasAuthority('${RegulatoryPermissions.BINDING_REQUEST}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.PLATFORM)
    @Operation(
        summary = "Request a regulatory binding",
        description =
            "Requests a pending binding of the tenant to a pack. An unbound tenant takes an " +
                "initial binding with no date, which starts on its business date at approval; a " +
                "bound tenant takes a change dated after its business date. The requester is " +
                "its maker and may not approve it. Requires `regulatory_binding.request` and " +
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
            responseCode = "201",
            description = "Binding requested; Location is the binding's URL",
            content = [Content(schema = Schema(implementation = RegulatoryBindingResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "The tenant does not exist (regulatory.binding_tenant_not_found)",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "A binding is already pending, the tenant is the platform organisation, the " +
                    "tenant is not operating, or the dates overlap another binding " +
                    "(regulatory.binding_dates_overlap)",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The market is not deployed, the pack is unknown, retired or of another market, " +
                    "the pack is the one bound, or the date is missing, given when not allowed, " +
                    "not after the business date or not after the binding it ends",
        ),
    )
    fun requestBinding(
        @PathVariable("tenant_id") tenantId: UUID,
        @RequestBody @Valid request: RequestRegulatoryBindingRequest,
    ): ResponseEntity<RegulatoryBindingResponse> {
        val actorId = RegulatoryCaller.platformActorId()
        val written =
            changes.request(
                RequestBindingChangeCommand(
                    actorId = actorId,
                    organisationId = tenantId,
                    packCode = checkNotNull(request.regulatoryPackCode),
                    effectiveFrom = request.effectiveFrom,
                ),
            )
        val binding =
            queries
                .get(
                    RegulatoryCaller.platformActor(),
                    tenantId,
                    written.id,
                ).toResponse()
        val location = ApiPaths.platformTenantRegulatoryBindings(tenantId) + "/${written.id}"
        return ResponseEntity.created(URI(location)).body(binding)
    }

    /** Approves a pending binding of the tenant; its predecessor ends the day before. */
    @PostMapping("/{binding_id}/approve")
    @PreAuthorize("hasAuthority('${RegulatoryPermissions.BINDING_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.PLATFORM)
    @Operation(
        summary = "Approve a regulatory binding",
        description =
            "Approves a PENDING_APPROVAL binding, which comes into force; the binding it changes " +
                "ends the day before. The approver is a person other than the requester. " +
                "Requires `regulatory_binding.approve` and `regulatory_pack.view` in the " +
                "platform organisation.",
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
            description = "The binding after the approval",
            content = [Content(schema = Schema(implementation = RegulatoryBindingResponse::class))],
        ),
        ApiResponse(
            responseCode = "403",
            description = "The caller is the binding's requester",
        ),
        ApiResponse(
            responseCode = "404",
            description = "The tenant or the binding does not exist for that tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The binding is not PENDING_APPROVAL, changed since it was read, the tenant is " +
                    "not operating or is the platform organisation, or the dates overlap another " +
                    "binding (regulatory.binding_dates_overlap)",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The market is not deployed, the pack is unknown, retired or of another market, " +
                    "or the start is no longer after the business date or the binding it ends",
        ),
    )
    fun approve(
        @PathVariable("tenant_id") tenantId: UUID,
        @PathVariable("binding_id") bindingId: UUID,
    ): RegulatoryBindingResponse {
        val actorId = RegulatoryCaller.platformActorId()
        val written =
            changes.approve(
                BindingDecisionCommand(
                    actorId = actorId,
                    organisationId = tenantId,
                    bindingId = bindingId,
                ),
            )
        return queries.get(RegulatoryCaller.platformActor(), tenantId, written.id).toResponse()
    }

    /** Rejects a pending binding of the tenant with the checker's reason. */
    @PostMapping("/{binding_id}/reject")
    @PreAuthorize("hasAuthority('${RegulatoryPermissions.BINDING_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.PLATFORM)
    @Operation(
        summary = "Reject a regulatory binding",
        description =
            "Rejects a PENDING_APPROVAL binding with the checker's reason; the tenant stays on " +
                "its pack. The rejecter is a person other than the requester. Requires " +
                "`regulatory_binding.approve` and `regulatory_pack.view` in the platform " +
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
            description = "The binding after the rejection",
            content = [Content(schema = Schema(implementation = RegulatoryBindingResponse::class))],
        ),
        ApiResponse(
            responseCode = "403",
            description = "The caller is the binding's requester",
        ),
        ApiResponse(
            responseCode = "404",
            description = "The tenant or the binding does not exist for that tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The binding is not PENDING_APPROVAL, changed since it was read, the tenant is " +
                    "not operating or is the platform organisation",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing, blank or longer than 500 characters",
        ),
    )
    fun reject(
        @PathVariable("tenant_id") tenantId: UUID,
        @PathVariable("binding_id") bindingId: UUID,
        @RequestBody(required = false) @Valid request: RegulatoryReasonRequest?,
    ): RegulatoryBindingResponse {
        val actorId = RegulatoryCaller.platformActorId()
        val written =
            changes.reject(
                BindingDecisionCommand(
                    actorId = actorId,
                    organisationId = tenantId,
                    bindingId = bindingId,
                    reason = request?.reason,
                ),
            )
        return queries.get(RegulatoryCaller.platformActor(), tenantId, written.id).toResponse()
    }
}
