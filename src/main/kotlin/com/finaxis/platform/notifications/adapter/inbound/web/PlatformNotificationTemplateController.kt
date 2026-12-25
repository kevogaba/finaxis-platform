package com.finaxis.platform.notifications.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.notifications.adapter.inbound.web.dto.NotificationTemplateResponse
import com.finaxis.platform.notifications.adapter.inbound.web.dto.PutDefaultNotificationTemplateRequest
import com.finaxis.platform.notifications.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.notifications.application.template.DefaultNotificationTemplateService
import com.finaxis.platform.notifications.application.template.PutDefaultTemplateCommand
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

/** The default message templates every tenant falls back to, for the platform (ADR 0062). */
@RestController
@RequestMapping(ApiPaths.Routes.PLATFORM_NOTIFICATION_TEMPLATES, version = ApiPaths.VERSION)
@Tag(
    name = "Platform Notification Templates",
    description = "Default member message templates",
)
@SecurityRequirement(name = "bearer-key")
@Validated
class PlatformNotificationTemplateController(
    private val templates: DefaultNotificationTemplateService,
) {
    /** Lists the platform defaults. */
    @GetMapping
    @PreAuthorize("hasAuthority('${NotificationPermissions.TEMPLATE_VIEW}')")
    @Operation(
        summary = "List default message templates",
        description =
            "Lists the platform default templates by event, channel and language. Requires " +
                "`notification_template.view` in the platform organisation.",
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
                NotificationCaller.platform(),
                TemplateFilter(eventCode, channel, language, page, size),
            )
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Rewrites the text of one default. */
    @PutMapping("/{event_code}/{channel}/{language}")
    @PreAuthorize("hasAuthority('${NotificationPermissions.DEFAULT_TEMPLATE_MANAGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.PLATFORM)
    @Operation(
        summary = "Change a default message template",
        description =
            "Rewrites the subject and body of a platform default, for every organisation " +
                "without its own text. Requires `notification_default_template.manage` in the " +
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
        ApiResponse(responseCode = "200", description = "The default template"),
        ApiResponse(
            responseCode = "404",
            description = "No default exists for this event, channel and language",
        ),
        ApiResponse(responseCode = "409", description = "The row version is out of date"),
        ApiResponse(
            responseCode = "422",
            description = "The subject, body or a placeholder is not admissible",
        ),
    )
    fun put(
        @PathVariable("event_code") eventCode: String,
        @PathVariable channel: String,
        @PathVariable language: String,
        @RequestBody @Valid request: PutDefaultNotificationTemplateRequest,
    ): NotificationTemplateResponse =
        templates
            .put(
                PutDefaultTemplateCommand(
                    actorId = NotificationCaller.platform(),
                    eventCode = eventCode,
                    channel = channel,
                    language = language,
                    subject = request.subject,
                    body = checkNotNull(request.body),
                    rowVersion = checkNotNull(request.rowVersion),
                ),
            ).toResponse()
}
