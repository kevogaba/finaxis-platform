package com.finaxis.platform.notifications.adapter.outbound.email

import com.finaxis.platform.common.integration.IntegrationFailureKind
import com.finaxis.platform.notifications.application.port.outbound.email.EmailDeliveryException
import jakarta.mail.SendFailedException
import jakarta.mail.internet.AddressException
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException
import org.eclipse.angus.mail.smtp.SMTPSendFailedException
import org.eclipse.angus.mail.smtp.SMTPSenderFailedException
import org.eclipse.angus.mail.util.MailConnectException
import org.springframework.mail.MailAuthenticationException
import org.springframework.mail.MailParseException
import org.springframework.mail.MailPreparationException
import org.springframework.mail.MailSendException
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLHandshakeException

/** Turns a failed SMTP send into one of the six failure kinds, by type and reply code only. */
internal object SmtpFailures {
    /** Classifies [failure], which ended one attempt to send an email. */
    fun classify(failure: Throwable): EmailDeliveryException =
        EmailDeliveryException(kindOf(failure), "SMTP send failed.", failure)

    private fun kindOf(failure: Throwable): IntegrationFailureKind =
        when (failure) {
            is MailAuthenticationException -> {
                IntegrationFailureKind.MISCONFIGURED
            }

            is MailParseException, is MailPreparationException -> {
                IntegrationFailureKind.REJECTED
            }

            else -> {
                // A refused sender hides behind a general refusal, so it is looked for first.
                val causes = failure.causes().sortedByDescending { it is SMTPSenderFailedException }
                causes.firstNotNullOfOrNull { it.replyKind() } ?: connectionKind(causes)
            }
        }

    /** What the mail server or the address parser said, when either said something. */
    private fun Throwable.replyKind(): IntegrationFailureKind? =
        when {
            this is AddressException -> {
                IntegrationFailureKind.REJECTED
            }

            // Our own sender address or login is refused, not the recipient.
            this is SMTPSenderFailedException -> {
                kindOfReply(returnCode, SENDER_REFUSED)
            }

            this is SMTPAddressFailedException -> {
                kindOfReply(returnCode)
            }

            this is SMTPSendFailedException -> {
                kindOfReply(returnCode)
            }

            this is SendFailedException && !invalidAddresses.isNullOrEmpty() -> {
                IntegrationFailureKind.REJECTED
            }

            else -> {
                null
            }
        }

    private fun kindOfReply(
        code: Int,
        refused: IntegrationFailureKind = IntegrationFailureKind.REJECTED,
    ): IntegrationFailureKind? =
        when (code) {
            in LOGIN_REPLIES -> IntegrationFailureKind.MISCONFIGURED
            in TEMPORARY_REPLIES -> IntegrationFailureKind.UNAVAILABLE
            in PERMANENT_REPLIES -> refused
            else -> null
        }

    /** No reply: once connected, a lost answer may hide a message that was accepted. */
    private fun connectionKind(causes: List<Throwable>): IntegrationFailureKind =
        when {
            causes.any { it.isNeverSent() } -> {
                IntegrationFailureKind.UNAVAILABLE
            }

            causes.any { it is IOException || it is TimeoutException || it.isUnanswered() } -> {
                IntegrationFailureKind.OUTCOME_UNKNOWN
            }

            else -> {
                IntegrationFailureKind.UNAVAILABLE
            }
        }

    private fun Throwable.isNeverSent(): Boolean =
        this is MailConnectException ||
            this is ConnectException ||
            this is UnknownHostException ||
            this is SSLHandshakeException

    /** The server closed the connection in good order, but without answering the whole message. */
    private fun Throwable.isUnanswered(): Boolean =
        this is SMTPSendFailedException && command?.trim() == END_OF_MESSAGE

    /** The failure, the failures Spring keeps per message, and everything that caused them. */
    private fun Throwable.causes(): List<Throwable> {
        val perMessage = (this as? MailSendException)?.messageExceptions.orEmpty()
        return (listOf(this) + perMessage)
            .flatMap { start -> generateSequence(start) { it.cause }.take(MAX_CAUSES) }
    }

    private const val MAX_CAUSES = 20
    private const val END_OF_MESSAGE = "."
    private val SENDER_REFUSED = IntegrationFailureKind.MISCONFIGURED
    private val LOGIN_REPLIES = setOf(530, 534, 535, 538)
    private val TEMPORARY_REPLIES = 400..499
    private val PERMANENT_REPLIES = 500..599
}
