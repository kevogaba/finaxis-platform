package com.finaxis.platform.notifications.application.template

import com.finaxis.platform.notifications.domain.NotificationChannel
import java.time.Instant
import java.util.UUID

/** A stored template; [organisationId] is null for a platform default. */
data class NotificationTemplate(
    val id: UUID,
    val organisationId: UUID?,
    val eventCode: String,
    val channel: NotificationChannel,
    val language: String,
    val subject: String?,
    val body: String,
    val active: Boolean,
    val rowVersion: Long,
    val updatedAt: Instant,
)

/** The key of one tenant override. */
data class TemplateKey(
    val organisationId: UUID,
    val eventCode: String,
    val channel: NotificationChannel,
    val language: String,
)

/** What a tenant may set on its override. */
data class TemplateContent(
    val subject: String?,
    val body: String,
    val active: Boolean,
)

/** The filter and page of a template listing. */
data class TemplateFilter(
    val eventCode: String?,
    val channel: NotificationChannel?,
    val language: String?,
    val page: Int,
    val size: Int,
)

/** One page of templates and the total of all matches. */
data class TemplatePage(
    val items: List<NotificationTemplate>,
    val totalItems: Long,
)

/**
 * `notification_template`. A tenant statement names the tenant and reads a platform row with it
 * without writing it; a `...Default` statement touches platform rows only.
 */
interface NotificationTemplateStore {
    /** The tenant's own templates first, then the platform's, each by event, channel, language. */
    fun search(
        organisationId: UUID,
        filter: TemplateFilter,
    ): TemplatePage

    /** The platform's templates alone, by event, channel, language. */
    fun searchDefaults(filter: TemplateFilter): TemplatePage

    /** The platform default of the key, locked `FOR UPDATE`, or null. */
    fun lockDefault(
        eventCode: String,
        channel: NotificationChannel,
        language: String,
    ): NotificationTemplate?

    /** Rewrites the platform default [id]. */
    fun updateDefault(
        id: UUID,
        content: TemplateContent,
        actorId: UUID,
    ): NotificationTemplate

    /** The active templates of one event and channel: the tenant's and the platform's. */
    fun active(
        organisationId: UUID,
        eventCode: String,
        channel: NotificationChannel,
    ): List<NotificationTemplate>

    /** Inserts the override, or returns null when the key already has one. */
    fun insertIfAbsent(
        key: TemplateKey,
        content: TemplateContent,
        actorId: UUID,
    ): NotificationTemplate?

    /** The override of [key], locked `FOR UPDATE`, or null. */
    fun lock(key: TemplateKey): NotificationTemplate?

    /** Rewrites the override [id] of [organisationId]. */
    fun update(
        organisationId: UUID,
        id: UUID,
        content: TemplateContent,
        actorId: UUID,
    ): NotificationTemplate
}
