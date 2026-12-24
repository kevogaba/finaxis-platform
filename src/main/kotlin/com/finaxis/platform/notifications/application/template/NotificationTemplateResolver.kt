package com.finaxis.platform.notifications.application.template

import com.finaxis.platform.notifications.NotificationBusinessDateLookup
import com.finaxis.platform.notifications.domain.NotificationChannel
import com.finaxis.platform.notifications.domain.NotificationEvent
import com.finaxis.platform.notifications.domain.TemplateText
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.springframework.stereotype.Component
import java.util.UUID

private val LINE_BREAKS = Regex("[\\r\\n\\u2028\\u2029]+")

/** A message ready to send; never stored or logged. */
data class RenderedMessage(
    val subject: String?,
    val body: String,
) {
    /** Hides the text, which names the recipient. */
    override fun toString(): String = "RenderedMessage(redacted)"
}

/** The template's text with [values] in its placeholders. */
fun NotificationTemplate.render(values: Map<String, String>): RenderedMessage =
    RenderedMessage(
        subject =
            subject?.let { text ->
                TemplateText.render(text, values).replace(LINE_BREAKS, " ")
            },
        body = TemplateText.render(body, values),
    )

/**
 * Chooses the template of a message (ADR 0062 W7): the recipient's preferred language, then the
 * default language of the tenant's pack, then English; within a language the tenant's active
 * override wins over the platform default. A tenant with no pack binding has English as its
 * default.
 */
@Component
class NotificationTemplateResolver(
    private val store: NotificationTemplateStore,
    private val policy: RegulatoryPolicy,
    private val businessDates: NotificationBusinessDateLookup,
) {
    /** The template to send, or null when no active one exists in any candidate language. */
    fun resolve(
        organisationId: UUID,
        event: NotificationEvent,
        channel: NotificationChannel,
        preferredLanguage: String?,
    ): NotificationTemplate? {
        val templates = store.active(organisationId, event.code, channel)

        fun pick(language: String?): NotificationTemplate? {
            val inLanguage = templates.filter { it.language == language }
            return inLanguage.firstOrNull { it.organisationId != null }
                ?: inLanguage.firstOrNull()
        }
        return pick(preferredLanguage)
            ?: pick(tenantDefaultLanguage(organisationId))
            ?: pick(LAST_RESORT_LANGUAGE)
    }

    private fun tenantDefaultLanguage(organisationId: UUID): String? =
        businessDates
            .currentBusinessDate(organisationId)
            ?.let { policy.boundSnapshot(organisationId, it)?.defaultLanguage() }
}
