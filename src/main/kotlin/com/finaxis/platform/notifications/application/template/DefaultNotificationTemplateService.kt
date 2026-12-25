package com.finaxis.platform.notifications.application.template

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.notifications.NotificationPermissionGuard
import com.finaxis.platform.notifications.domain.NotificationChannel
import com.finaxis.platform.notifications.domain.NotificationEvent
import com.finaxis.platform.notifications.domain.NotificationPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** The new text of one platform default, against the version the editor read. */
data class PutDefaultTemplateCommand(
    val actorId: UUID,
    val eventCode: String,
    val channel: String,
    val language: String,
    val subject: String?,
    val body: String,
    val rowVersion: Long,
)

/**
 * The platform default templates (ADR 0062, owner decision): a platform administrator reads them
 * and rewrites the text of one, with the change recorded in the platform organisation. A default
 * is never created or switched off here: migrations seed them, and every message needs one.
 */
@Service
class DefaultNotificationTemplateService(
    private val guard: NotificationPermissionGuard,
    private val store: NotificationTemplateStore,
    private val recorder: NotificationTemplateRecorder,
) {
    /** A page of the platform defaults. */
    @GatedRead
    @Transactional(readOnly = true)
    fun search(
        actorId: UUID,
        filter: TemplateFilter,
    ): TemplatePage {
        require(actorId, NotificationPermissions.TEMPLATE_VIEW)
        requireValidPage(filter.page, filter.size)
        return store.searchDefaults(filter)
    }

    /**
     * Rewrites the subject and body of an existing default. A repeat of the current text changes
     * and records nothing.
     */
    @Transactional
    fun put(command: PutDefaultTemplateCommand): NotificationTemplate {
        require(command.actorId, NotificationPermissions.DEFAULT_TEMPLATE_MANAGE)
        val event = NotificationEvent.of(command.eventCode)
        val channel = NotificationChannel.entries.firstOrNull { it.name == command.channel }
        val before =
            if (event == null || channel == null) {
                null
            } else {
                store.lockDefault(event.code, channel, command.language)
            }
        if (before == null) throw ResourceNotFoundException()
        if (before.rowVersion != command.rowVersion) {
            throw ConflictException(
                code = NotificationTemplateErrors.STALE,
                safeDetail = "The template changed since it was read.",
            )
        }
        val content = TemplateContent(command.subject, command.body, before.active)
        TemplateRules.requireValid(checkNotNull(event), before.channel, content)
        if (before.subject == content.subject && before.body == content.body) return before
        val after = store.updateDefault(before.id, content, command.actorId)
        recorder.changed(command.actorId, before, after)
        return after
    }

    private fun require(
        actorId: UUID,
        permission: String,
    ) {
        guard.requireTenantPermission(actorId, PlatformOrganisation.ID, permission)
    }
}
