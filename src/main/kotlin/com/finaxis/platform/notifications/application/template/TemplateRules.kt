package com.finaxis.platform.notifications.application.template

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.notifications.domain.NotificationChannel
import com.finaxis.platform.notifications.domain.NotificationEvent
import com.finaxis.platform.notifications.domain.TemplateText

/** What the text of a template must be, for a tenant's override and a platform default alike. */
internal object TemplateRules {
    private const val SUBJECT_LIMIT = 200
    private const val LINE_ENDS = "\n\u2028\u2029"
    private const val SMS_LIMIT = 480
    private const val EMAIL_LIMIT = 4000

    /** Refuses a subject, body or placeholder that [event] does not admit on [channel]. */
    fun requireValid(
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
}
