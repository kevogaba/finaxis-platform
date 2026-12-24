package com.finaxis.platform.notifications.adapter.outbound.email

import com.finaxis.platform.common.integration.ExternalIntegration
import com.finaxis.platform.common.integration.IntegrationFailureKind
import com.finaxis.platform.notifications.application.port.outbound.email.EmailCategory
import com.finaxis.platform.notifications.application.port.outbound.email.EmailContent
import com.finaxis.platform.notifications.application.port.outbound.email.EmailDeliveryException
import com.finaxis.platform.notifications.application.port.outbound.email.EmailDeliveryReceipt
import com.finaxis.platform.notifications.application.port.outbound.email.EmailGateway
import com.finaxis.platform.notifications.application.port.outbound.email.EmailMessage
import jakarta.mail.MessagingException
import jakarta.mail.internet.MimeMessage
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.mail.javamail.MimeMessageHelper
import java.io.UnsupportedEncodingException

/**
 * Sends multipart (HTML + plain-text) Finaxis application emails over SMTP via Spring Mail. Each
 * send is one attempt through [integration], which classifies its failure with [SmtpFailures].
 */
class SpringMailEmailGateway(
    private val mailSender: JavaMailSender,
    private val renderer: EmailTemplateRenderer,
    private val properties: EmailProperties,
    private val integration: ExternalIntegration,
) : EmailGateway {
    override fun send(message: EmailMessage): EmailDeliveryReceipt {
        val content = message.content
        if (content != null) return deliver(plainText(message, content))
        val spec = TEMPLATES.getValue(message.category)
        val model =
            mapOf(
                "recipientDisplayName" to message.recipientDisplayName,
                "organisationDisplayName" to message.organisationDisplayName,
                "appUrl" to properties.appBaseUrl,
            )
        val html = renderer.render(spec.htmlTemplate, model)
        val text = renderer.render(spec.textTemplate, model)
        val mimeMessage = mailSender.createMimeMessage()
        prepare(mimeMessage, message, spec.subject(message.organisationDisplayName), true) {
            it.setText(text, html)
        }
        return deliver(mimeMessage)
    }

    private fun plainText(
        message: EmailMessage,
        content: EmailContent,
    ): MimeMessage =
        mailSender.createMimeMessage().also { mimeMessage ->
            prepare(mimeMessage, message, content.subject, false) { it.setText(content.text) }
        }

    private fun deliver(mimeMessage: MimeMessage): EmailDeliveryReceipt =
        integration.call {
            mailSender.send(mimeMessage)
            EmailDeliveryReceipt(mimeMessage.messageID)
        }

    /**
     * Populates [mimeMessage] via [MimeMessageHelper], whose setters throw raw
     * `jakarta.mail.MessagingException`/`UnsupportedEncodingException` directly — never a Spring
     * `MailException` subtype — since this utility sits below the `JavaMailSender` abstraction.
     */
    private fun prepare(
        mimeMessage: MimeMessage,
        message: EmailMessage,
        subject: String,
        multipart: Boolean,
        body: (MimeMessageHelper) -> Unit,
    ) {
        try {
            val helper = MimeMessageHelper(mimeMessage, multipart, "UTF-8")
            helper.setFrom(properties.fromAddress, properties.fromDisplayName)
            helper.setTo(message.recipientEmail)
            helper.setSubject(subject)
            body(helper)
        } catch (ex: MessagingException) {
            throw ex.toPreparationFailure()
        } catch (ex: UnsupportedEncodingException) {
            throw ex.toPreparationFailure()
        }
    }

    private fun Exception.toPreparationFailure() =
        EmailDeliveryException(
            IntegrationFailureKind.REJECTED,
            "Failed to prepare email message",
            this,
        )

    private companion object {
        val TEMPLATES =
            mapOf(
                EmailCategory.WELCOME to
                    TemplateSpec(
                        subject = { organisationName -> "Welcome to $organisationName on Finaxis" },
                        htmlTemplate = "email/welcome.ftlh",
                        textTemplate = "email/welcome.txt.ftl",
                    ),
                EmailCategory.ORGANISATION_INVITE to
                    TemplateSpec(
                        subject = { organisationName ->
                            "You've been invited to join $organisationName on Finaxis"
                        },
                        htmlTemplate = "email/organisation-invite.ftlh",
                        textTemplate = "email/organisation-invite.txt.ftl",
                    ),
            )
    }
}

private data class TemplateSpec(
    val subject: (String) -> String,
    val htmlTemplate: String,
    val textTemplate: String,
)
