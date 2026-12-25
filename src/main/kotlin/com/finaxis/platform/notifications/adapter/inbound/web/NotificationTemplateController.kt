package com.finaxis.platform.notifications.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.notifications.adapter.inbound.web.dto.NotificationTemplateResponse
import com.finaxis.platform.notifications.adapter.inbound.web.dto.PutNotificationTemplateRequest
import com.finaxis.platform.notifications.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.notifications.application.template.NotificationTemplateService
import com.finaxis.platform.notifications.application.template.PutTemplateCommand
import com.finaxis.platform.notifications.application.template.TemplateContent
import com.finaxis.platform.notifications.application.template.TemplateFilter
import com.finaxis.platform.notifications.domain.NotificationChannel
import com.finaxis.platform.notifications.domain.NotificationPermissions
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * The message templates a tenant sends from (ADR 0062 D13, W7; #536). The read carries no
 * `@PreAuthorize`: the `@GatedRead` service method is its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.NOTIFICATION_TEMPLATES, version = ApiPaths.VERSION)
@Tag(name = "Notification templates", description = "Member message templates (#536)")
@SecurityRequirement(name = "bearer-key")
@Validated
class NotificationTemplateController(
    private val templates: NotificationTemplateService,
) {
    /** Lists the tenant's overrides, then the platform defaults. */
    @GetMapping
    @Operation(
        summary = "List message templates",
        description =
            "Lists the organisation's own templates first, then the platform defaults. " +
                "Each names its event's `placeholders` and `required_placeholders`. " +
                "Requires `notification_template.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Template page"),
        ApiResponse(
            responseCode = "400",
            description = "The page or size is out of range, or the channel is unknown",
        ),
    )
    fun list(
        @RequestParam("event_code", required = false) eventCode: String?,
        @RequestParam(required = false) channel: NotificationChannel?,
        @RequestParam(required = false) language: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<NotificationTemplateResponse> {
        val result =
            templates.search(
                NotificationCaller.tenant(),
                TemplateFilter(eventCode, channel, language, page, size),
            )
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Creates or replaces the tenant's own template. */
    @PutMapping("/{event_code}/{channel}/{language}")
    @PreAuthorize("hasAuthority('${NotificationPermissions.TEMPLATE_MANAGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Set a message template",
        description =
            "Creates or replaces the organisation's template for one event, channel and " +
                "language. Requires `notification_template.manage`.",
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
        ApiResponse(responseCode = "200", description = "The organisation's template"),
        ApiResponse(
            responseCode = "404",
            description = "No message is sent for this event on this channel",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The organisation has no business date, or `row_version` is stale",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The language is not supported, or the subject, body or a placeholder is not " +
                    "admissible",
        ),
    )
    fun put(
        @PathVariable("event_code") eventCode: String,
        @PathVariable channel: String,
        @PathVariable language: String,
        @RequestBody @Valid request: PutNotificationTemplateRequest,
    ): NotificationTemplateResponse =
        templates
            .put(
                PutTemplateCommand(
                    actor = NotificationCaller.tenant(),
                    eventCode = eventCode,
                    channel = channel,
                    language = language,
                    content =
                        TemplateContent(
                            subject = request.subject,
                            body = checkNotNull(request.body),
                            active = checkNotNull(request.active),
                        ),
                    rowVersion = request.rowVersion,
                ),
            ).toResponse()
}
