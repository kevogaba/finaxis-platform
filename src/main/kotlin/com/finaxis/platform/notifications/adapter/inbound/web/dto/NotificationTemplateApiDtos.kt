package com.finaxis.platform.notifications.adapter.inbound.web.dto

import com.finaxis.platform.notifications.application.template.NotificationTemplate
import io.swagger.v3.oas.annotations.media.Schema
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
)

/** The response of one template. */
internal fun NotificationTemplate.toResponse() =
    NotificationTemplateResponse(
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
    )
