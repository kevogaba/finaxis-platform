package com.finaxis.platform.notifications.application.port.outbound.email

import com.finaxis.platform.common.integration.IntegrationException
import com.finaxis.platform.common.integration.IntegrationFailureKind

/** Categorizes a Finaxis application email for template selection and metric tagging. */
enum class EmailCategory {
    WELCOME,
    ORGANISATION_INVITE,

    /** A member message whose text comes from its template. */
    MEMBER_MESSAGE,
}

/** A ready plain-text email. */
data class EmailContent(
    val subject: String,
    val text: String,
) {
    override fun toString(): String = "EmailContent([redacted])"
}

/**
 * The recipient and business context needed to render and deliver one Finaxis application
 * email. [content] is set for a member message only; it is sent and never stored or logged.
 */
data class EmailMessage(
    val category: EmailCategory,
    val recipientEmail: String,
    val recipientDisplayName: String,
    val organisationDisplayName: String,
    val content: EmailContent? = null,
)

/** Confirms an email was accepted for delivery by the underlying transport. */
data class EmailDeliveryReceipt(
    val messageId: String?,
)

/** A failed attempt to render or deliver an email. */
class EmailDeliveryException(
    kind: IntegrationFailureKind,
    message: String,
    cause: Throwable? = null,
) : IntegrationException(kind, message, cause)

/**
 * Outbound port for rendering and delivering Finaxis application emails, owned by the
 * notifications module. Implementations must never be called synchronously inside a
 * tenant/user provisioning transaction — callers invoke this only from durable JobRunr
 * background jobs.
 */
fun interface EmailGateway {
    /**
     * @throws EmailDeliveryException for every failure; its kind says whether a retry can help
     */
    fun send(message: EmailMessage): EmailDeliveryReceipt
}
