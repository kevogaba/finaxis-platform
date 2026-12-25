package com.finaxis.platform.notifications.adapter.inbound.web.dto

import com.finaxis.platform.notifications.application.template.NotificationTemplate
import com.finaxis.platform.notifications.domain.NotificationEvent
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** A tenant's own text for one event, channel and language. */
data class PutNotificationTemplateRequest(
    @field:Size(max = 200)
    @field:Schema(description = "Email only, and required there.")
    val subject: String?,
    @field:NotBlank
    @field:Size(max = 4000)
    @field:Schema(
        description = "Text with {placeholder} names of the event; an SMS is at most 480.",
        example = "{society_name}: Dear {member_name}, welcome.",
    )
    val body: String?,
    @field:NotNull
    @field:Schema(description = "An inactive template is ignored: the platform default is sent.")
    val active: Boolean?,
    @field:Min(0)
    @field:Schema(
        description =
            "The `row_version` of the organisation's own template as read; a newer one is a " +
                "409. Omit to overwrite, or to create.",
    )
    val rowVersion: Long? = null,
)

/** The new text of a platform default. */
data class PutDefaultNotificationTemplateRequest(
    @field:Size(max = 200)
    @field:Schema(description = "Email only, and required there.")
    val subject: String?,
    @field:NotBlank
    @field:Size(max = 4000)
    @field:Schema(
        description = "Text with {placeholder} names of the event; an SMS is at most 480.",
        example = "{society_name}: Dear {member_name}, welcome.",
    )
    val body: String?,
    @field:NotNull
    @field:Min(0)
    @field:Schema(description = "The row version the editor read.")
    val rowVersion: Long?,
)

/** A template as the API shows it. */
data class NotificationTemplateResponse(
    val id: UUID,
    val eventCode: String,
    val channel: String,
    val language: String,
    val subject: String?,
    val body: String,
    val active: Boolean,
    @field:Schema(allowableValues = ["PLATFORM", "TENANT"])
    val scope: String,
    val updatedAt: OffsetDateTime,
    val rowVersion: Long,
    @field:Schema(description = "The {placeholder} names the event's templates may hold.")
    val placeholders: List<String>,
    @field:Schema(description = "Those a body cannot leave out.")
    val requiredPlaceholders: List<String>,
)

/** The response of one template. */
internal fun NotificationTemplate.toResponse(): NotificationTemplateResponse {
    val event = NotificationEvent.of(eventCode)
    return NotificationTemplateResponse(
        id = id,
        eventCode = eventCode,
        channel = channel.name,
        language = language,
        subject = subject,
        body = body,
        active = active,
        scope = if (organisationId == null) "PLATFORM" else "TENANT",
        updatedAt = OffsetDateTime.ofInstant(updatedAt, ZoneOffset.UTC),
        rowVersion = rowVersion,
        placeholders = event?.placeholders.orEmpty().sorted(),
        requiredPlaceholders = event?.required.orEmpty().sorted(),
    )
}
