package com.finaxis.platform.notifications.application.template

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.notifications.NotificationBusinessDateLookup
import com.finaxis.platform.notifications.NotificationPermissionGuard
import com.finaxis.platform.notifications.domain.NotificationChannel
import com.finaxis.platform.notifications.domain.NotificationEvent
import com.finaxis.platform.notifications.domain.NotificationPermissions
import com.finaxis.platform.notifications.domain.TemplateText
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** The person and tenant of a template route. */
data class NotificationActor(
    val actorId: UUID,
    val organisationId: UUID,
)

/** A tenant's template for one event, channel and language, set whole. */
data class PutTemplateCommand(
    val actor: NotificationActor,
    val eventCode: String,
    val channel: String,
    val language: String,
    val content: TemplateContent,
    /** The version of the tenant's own template the caller read; null overwrites any. */
    val rowVersion: Long? = null,
)

/** The stable codes of the template refusals. */
object NotificationTemplateErrors {
    /** The language is not one the tenant's pack supports. */
    const val LANGUAGE_UNSUPPORTED = "notification.template_language_unsupported"

    /** The subject is missing on an email, present on an SMS, or not one bounded line. */
    const val SUBJECT_INVALID = "notification.template_subject_invalid"

    /** The body is blank, too long or holds a control character. */
    const val BODY_INVALID = "notification.template_body_invalid"

    /** A placeholder is unknown or malformed, or a required one is missing. */
    const val PLACEHOLDER_INVALID = "notification.template_placeholder_invalid"

    /** The tenant's template changed since the caller read it. */
    const val STALE = "notification.template_stale"

    /** The tenant has no business date to read its pack on. */
    const val BUSINESS_DATE_MISSING = "notification.business_date_missing"
}

/**
 * The tenant's message templates (ADR 0062 D13, W7): the platform defaults are read, and the
 * tenant's own overrides are set by one person, with the change recorded.
 */
@Service
class NotificationTemplateService(
    private val guard: NotificationPermissionGuard,
    private val store: NotificationTemplateStore,
    private val recorder: NotificationTemplateRecorder,
    private val policy: RegulatoryPolicy,
    private val businessDates: NotificationBusinessDateLookup,
) {
    /** A page of the platform defaults and the tenant's overrides. */
    @GatedRead
    @Transactional(readOnly = true)
    fun search(
        actor: NotificationActor,
        filter: TemplateFilter,
    ): TemplatePage {
        require(actor, NotificationPermissions.TEMPLATE_VIEW)
        requireValidPage(filter.page, filter.size)
        return store.search(actor.organisationId, filter)
    }

    /**
     * Creates or replaces the tenant's override. A repeat of the current content changes and
     * records nothing.
     */
    @Transactional
    fun put(command: PutTemplateCommand): NotificationTemplate {
        val actor = command.actor
        require(actor, NotificationPermissions.TEMPLATE_MANAGE)
        val event = NotificationEvent.of(command.eventCode)
        val channel = NotificationChannel.entries.firstOrNull { it.name == command.channel }
        if (event == null || channel !in event.channels) throw ResourceNotFoundException()
        val key =
            TemplateKey(actor.organisationId, event.code, checkNotNull(channel), command.language)
        // Switching an override off stays possible after the pack has dropped its language.
        if (command.content.active || store.lock(key) == null) {
            requireSupported(actor.organisationId, command.language)
        }
        requireValid(event, channel, command.content)
        command.rowVersion?.let { requireCurrent(key, it) }

        val inserted = store.insertIfAbsent(key, command.content, actor.actorId)
        if (inserted != null) {
            recorder.created(actor.actorId, inserted)
            return inserted
        }
        val before = checkNotNull(store.lock(key))
        if (TemplateContent(before.subject, before.body, before.active) == command.content) {
            return before
        }
        val after = store.update(actor.organisationId, before.id, command.content, actor.actorId)
        recorder.changed(actor.actorId, before, after)
        return after
    }

    /** Locks the override, so that it cannot change before this write commits. */
    private fun requireCurrent(
        key: TemplateKey,
        rowVersion: Long,
    ) {
        if (store.lock(key)?.rowVersion != rowVersion) {
            throw ConflictException(
                code = NotificationTemplateErrors.STALE,
                safeDetail = "The template changed since it was read.",
            )
        }
    }

    private fun require(
        actor: NotificationActor,
        permission: String,
    ) {
        guard.requireTenantPermission(actor.actorId, actor.organisationId, permission)
    }

    private fun requireSupported(
        organisationId: UUID,
        language: String,
    ) {
        val date =
            businessDates.currentBusinessDate(organisationId)
                ?: throw ConflictException(
                    code = NotificationTemplateErrors.BUSINESS_DATE_MISSING,
                    safeDetail = "The organisation has no business date.",
                )
        val supported =
            policy.boundSnapshot(organisationId, date)?.supportedLanguages()
                ?: listOf(LAST_RESORT_LANGUAGE)
        if (language !in supported) {
            refuse(
                NotificationTemplateErrors.LANGUAGE_UNSUPPORTED,
                "The language is not supported for this organisation.",
            )
        }
    }

    private fun requireValid(
        event: NotificationEvent,
        channel: NotificationChannel,
        content: TemplateContent,
    ) {
        val subject = content.subject
        val email = channel == NotificationChannel.EMAIL
        val misplaced = email != (subject != null)
        if (misplaced || (subject != null && !isLine(subject, SUBJECT_LIMIT))) {
            refuse(
                NotificationTemplateErrors.SUBJECT_INVALID,
                "An email needs a subject of one line, at most $SUBJECT_LIMIT characters; " +
                    "an SMS has none.",
            )
        }
        val limit = if (email) EMAIL_LIMIT else SMS_LIMIT
        if (!isText(content.body, limit)) {
            refuse(
                NotificationTemplateErrors.BODY_INVALID,
                "The body must be 1 to $limit characters of text.",
            )
        }
        val texts = listOfNotNull(subject, content.body)
        if (!texts.all { TemplateText.usesOnly(it, event.placeholders) } ||
            !event.required.all { TemplateText.holds(content.body, it) }
        ) {
            refuse(
                NotificationTemplateErrors.PLACEHOLDER_INVALID,
                "Use only the placeholders ${event.placeholders.sorted()}, and include " +
                    "${event.required.sorted()}.",
            )
        }
    }

    private fun isText(
        value: String,
        limit: Int,
    ): Boolean =
        value.isNotBlank() &&
            value.codePointCount(0, value.length) <= limit &&
            value.none { it.isISOControl() && it != '\n' }

    private fun isLine(
        value: String,
        limit: Int,
    ): Boolean = isText(value, limit) && value.none { it in LINE_ENDS }

    private fun refuse(
        code: String,
        detail: String,
    ): Nothing = throw InvalidOperationException(code = code, safeDetail = detail)

    private companion object {
        const val SUBJECT_LIMIT = 200
        const val LINE_ENDS = "\n\u2028\u2029"
        const val SMS_LIMIT = 480
        const val EMAIL_LIMIT = 4000
    }
}
