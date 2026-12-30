package com.finaxis.platform.notifications.application.dispatch

import com.finaxis.platform.common.integration.IntegrationException
import com.finaxis.platform.common.integration.IntegrationFailureKind
import com.finaxis.platform.common.jobs.JobStepGuard
import com.finaxis.platform.common.messaging.MessageWords
import com.finaxis.platform.common.messaging.MessageWordsQuery
import com.finaxis.platform.common.messaging.OneTimeValues
import com.finaxis.platform.common.messaging.OneTimeValuesQuery
import com.finaxis.platform.common.messaging.Recipient
import com.finaxis.platform.common.messaging.RecipientDirectory
import com.finaxis.platform.common.messaging.RecipientQuery
import com.finaxis.platform.notifications.application.port.outbound.email.EmailCategory
import com.finaxis.platform.notifications.application.port.outbound.email.EmailContent
import com.finaxis.platform.notifications.application.port.outbound.email.EmailGateway
import com.finaxis.platform.notifications.application.port.outbound.email.EmailMessage
import com.finaxis.platform.notifications.application.port.outbound.sms.SmsGateway
import com.finaxis.platform.notifications.application.port.outbound.sms.SmsMessage
import com.finaxis.platform.notifications.application.template.NotificationTemplate
import com.finaxis.platform.notifications.application.template.NotificationTemplateResolver
import com.finaxis.platform.notifications.application.template.render
import com.finaxis.platform.notifications.domain.NotificationChannel
import com.finaxis.platform.notifications.domain.NotificationEvent
import com.finaxis.platform.notifications.domain.TemplateText
import org.springframework.stereotype.Service
import java.util.UUID

private const val SOCIETY_NAME = "society_name"
private const val NO_ADDRESS = "NO_ADDRESS"
private const val CHANNEL_OFF = "CHANNEL_OFF"
private const val SUPERSEDED = "SUPERSEDED"
private const val SEND_STEP = "send-member-message"

/** Whether this deployment sends on a channel at all. */
fun interface MessageChannels {
    /** False when the channel is switched off, so a message on it is never sent. */
    fun isOn(channel: NotificationChannel): Boolean
}

/** A dispatch that no retry can send. */
class UnsendableMessageException(
    reason: String,
) : IntegrationException(IntegrationFailureKind.REJECTED, reason)

/** Leaves the send step undone: the message is no longer wanted. */
private class NoLongerWanted : RuntimeException()

/**
 * Sends one dispatch: the recipient and the template are resolved now, the text is built, handed to
 * the gateway and forgotten. Only the outcome is written. It holds no transaction over the call.
 * Only the gateway call is a job step: a retry after it succeeded sends nothing and writes `SENT`,
 * without the provider's reference and with the template recorded before the call. An event's
 * secret values ([OneTimeValues]) are made inside that step, so a retry that sends nothing makes
 * none, and one that sends again makes new ones. What an event says of its subject
 * ([MessageWords]) is asked for there too.
 */
@Service
@Suppress("LongParameterList") // The ports of one send; each is used directly.
class MemberMessageSender(
    private val store: NotificationDispatchStore,
    private val recipients: RecipientDirectory,
    private val templates: NotificationTemplateResolver,
    private val sms: SmsGateway,
    private val email: EmailGateway,
    private val secrets: List<OneTimeValues>,
    private val words: List<MessageWords>,
    private val channels: MessageChannels,
) {
    /** Does nothing for a dispatch already sent or skipped. */
    fun send(
        organisationId: UUID,
        dispatchId: UUID,
        steps: JobStepGuard,
    ) {
        val dispatch =
            store.find(organisationId, dispatchId)?.takeUnless { it.status.isFinal } ?: return
        val on = channels.isOn(dispatch.channel)
        val recipient =
            if (on) {
                recipients.resolve(
                    RecipientQuery(
                        organisationId,
                        dispatch.recipientKind,
                        dispatch.recipientId,
                        dispatch.eventCode,
                        dispatch.subjectId,
                    ),
                )
            } else {
                null
            }
        val address =
            when (dispatch.channel) {
                NotificationChannel.SMS -> recipient?.phoneNumber
                NotificationChannel.EMAIL -> recipient?.email
            }
        if (recipient == null || address == null) {
            val code = if (on) NO_ADDRESS else CHANNEL_OFF
            val skipped = DispatchOutcome(DispatchStatus.SKIPPED, failureCode = code)
            store.record(organisationId, dispatchId, skipped)
            return
        }
        sendTo(Target(organisationId, dispatchId, recipient, address), dispatch, steps)
    }

    private fun sendTo(
        target: Target,
        dispatch: NotificationDispatch,
        steps: JobStepGuard,
    ) {
        val event =
            NotificationEvent.of(dispatch.eventCode)
                ?: throw UnsendableMessageException("The event is not in the catalogue.")
        val template =
            templates.resolve(
                target.organisationId,
                event,
                dispatch.channel,
                target.recipient.language,
            ) ?: throw UnsendableMessageException("No active template.")
        val outcome =
            try {
                DispatchOutcome(
                    DispatchStatus.SENT,
                    providerReference = deliver(target, dispatch, template, steps),
                )
            } catch (_: NoLongerWanted) {
                DispatchOutcome(DispatchStatus.SKIPPED, failureCode = SUPERSEDED)
            }
        store.record(target.organisationId, target.dispatchId, outcome)
    }

    /** Records a failed attempt: `FAILED` once no retry follows, else still `PENDING`. */
    fun failed(
        organisationId: UUID,
        dispatchId: UUID,
        kind: IntegrationFailureKind,
        ends: Boolean,
    ) {
        val status = if (ends) DispatchStatus.FAILED else DispatchStatus.PENDING
        store.record(organisationId, dispatchId, DispatchOutcome(status, failureCode = kind.name))
    }

    private fun deliver(
        target: Target,
        dispatch: NotificationDispatch,
        template: NotificationTemplate,
        steps: JobStepGuard,
    ): String? {
        val (organisationId, dispatchId, recipient) = target
        val address = target.address
        val society =
            store.societyName(organisationId)
                ?: throw UnsendableMessageException("The tenant has no name.")
        val values = recipient.values + (SOCIETY_NAME to society)
        val text = listOfNotNull(template.subject, template.body)
        val secret = secrets.firstOrNull { it.eventCode == dispatch.eventCode }
        val said = words.firstOrNull { it.eventCode == dispatch.eventCode }
        val missing =
            NotificationEvent
                .of(template.eventCode)
                ?.placeholders
                .orEmpty()
                .filter { name ->
                    name !in values &&
                        name !in secret?.placeholders.orEmpty() &&
                        name !in said?.placeholders.orEmpty() &&
                        text.any { TemplateText.holds(it, name) }
                }
        if (missing.isNotEmpty()) {
            throw UnsendableMessageException("No value for the placeholders $missing.")
        }
        var reference: String? = null
        steps.runOnce(SEND_STEP) {
            val about = wordsOf(said, target, dispatch, template.language)
            val message = template.render(values + about + minted(secret, target, dispatch))
            store.sending(organisationId, dispatchId, template.id, template.language)
            reference =
                when (template.channel) {
                    NotificationChannel.SMS -> {
                        sms.send(SmsMessage(dispatchId, address, message.body)).providerReference
                    }

                    NotificationChannel.EMAIL -> {
                        email
                            .send(
                                EmailMessage(
                                    category = EmailCategory.MEMBER_MESSAGE,
                                    recipientEmail = address,
                                    recipientDisplayName =
                                        recipient.displayName
                                            ?: recipient.values["member_name"].orEmpty(),
                                    organisationDisplayName = society,
                                    content =
                                        EmailContent(message.subject.orEmpty(), message.body),
                                ),
                            ).messageId
                    }
                }
        }
        return reference
    }

    private fun wordsOf(
        said: MessageWords?,
        target: Target,
        dispatch: NotificationDispatch,
        language: String,
    ): Map<String, String> {
        if (said == null) return emptyMap()
        return said.of(
            MessageWordsQuery(
                target.organisationId,
                dispatch.recipientId,
                dispatch.subjectId,
                askedAs(dispatch),
                language,
            ),
        ) ?: throw NoLongerWanted()
    }

    private fun minted(
        secret: OneTimeValues?,
        target: Target,
        dispatch: NotificationDispatch,
    ): Map<String, String> {
        if (secret == null) return emptyMap()
        return secret.mint(
            OneTimeValuesQuery(
                target.organisationId,
                dispatch.recipientId,
                dispatch.subjectId,
                askedAs(dispatch),
            ),
        ) ?: throw NoLongerWanted()
    }

    /** The dedupe key the asker gave; each channel's dispatch adds its own name to it. */
    private fun askedAs(dispatch: NotificationDispatch): String =
        dispatch.dedupeKey.removeSuffix(":${dispatch.channel.name}")
}

/** One dispatch with a recipient who has an address on its channel. Never logged. */
private data class Target(
    val organisationId: UUID,
    val dispatchId: UUID,
    val recipient: Recipient,
    val address: String,
) {
    override fun toString(): String = "Target([redacted])"
}
