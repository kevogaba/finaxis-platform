package com.finaxis.platform.notifications.adapter.outbound.email

import com.finaxis.platform.common.integration.ExternalIntegration
import com.finaxis.platform.common.integration.ImmediateCircuitBreakers
import com.finaxis.platform.common.integration.IntegrationFailureKind
import com.finaxis.platform.notifications.application.port.outbound.email.EmailCategory
import com.finaxis.platform.notifications.application.port.outbound.email.EmailDeliveryException
import com.finaxis.platform.notifications.application.port.outbound.email.EmailMessage
import freemarker.template.Configuration
import io.github.resilience4j.bulkhead.Bulkhead
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import jakarta.mail.MessagingException
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException
import org.eclipse.angus.mail.smtp.SMTPSendFailedException
import org.eclipse.angus.mail.smtp.SMTPSenderFailedException
import org.springframework.mail.MailAuthenticationException
import org.springframework.mail.MailParseException
import org.springframework.mail.MailSendException
import org.springframework.mail.javamail.JavaMailSenderImpl
import java.io.File
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class SpringMailEmailGatewayTests {
    private val freemarkerConfig =
        Configuration(Configuration.VERSION_2_3_32).apply {
            setDirectoryForTemplateLoading(File("src/main/resources/templates"))
        }
    private val renderer = EmailTemplateRenderer(freemarkerConfig)
    private val properties = EmailProperties()
    private val message =
        EmailMessage(
            category = EmailCategory.WELCOME,
            recipientEmail = "member@example.test",
            recipientDisplayName = "Ada Lovelace",
            organisationDisplayName = "Acme Bank",
        )

    @Test
    fun `successful send returns a receipt with a message id`() {
        val mailSender = FakeJavaMailSender()
        val gateway = gateway(mailSender)

        val receipt = gateway.send(message)

        assertNotNull(receipt.messageId)
    }

    @Test
    fun `a refused login or sender address is a configuration problem`() {
        assertFailure(
            MailAuthenticationException("bad credentials"),
            IntegrationFailureKind.MISCONFIGURED,
        )
        val refused =
            SMTPSenderFailedException(InternetAddress("us@example.test"), "MAIL", 550, "no")
        assertFailure(sendFailure(refused), IntegrationFailureKind.MISCONFIGURED)
        val noLogin = SMTPSendFailedException("MAIL", 530, "login first", null, null, null, null)
        assertFailure(sendFailure(noLogin), IntegrationFailureKind.MISCONFIGURED)
    }

    @Test
    fun `a refused recipient is rejected and a temporary reply is not`() {
        val recipient = InternetAddress("member@example.test")
        assertFailure(MailParseException("bad address"), IntegrationFailureKind.REJECTED)
        assertFailure(
            sendFailure(SMTPAddressFailedException(recipient, "RCPT", 550, "no such user")),
            IntegrationFailureKind.REJECTED,
        )
        assertFailure(
            sendFailure(SMTPAddressFailedException(recipient, "RCPT", 450, "greylisted")),
            IntegrationFailureKind.UNAVAILABLE,
        )
    }

    @Test
    fun `an answer lost after connecting leaves the outcome unknown`() {
        assertFailure(
            sendFailure(MessagingException("read", SocketTimeoutException())),
            IntegrationFailureKind.OUTCOME_UNKNOWN,
        )
        assertFailure(
            sendFailure(MessagingException("connect", ConnectException())),
            IntegrationFailureKind.UNAVAILABLE,
        )
        assertFailure(sendFailure(Exception("other")), IntegrationFailureKind.UNAVAILABLE)
    }

    private fun sendFailure(cause: Exception) =
        MailSendException(mapOf<Any, Exception>(Any() to cause))

    @Test
    fun `malformed recipient address during message preparation is rejected`() {
        val mailSender = FakeJavaMailSender()
        val gateway = gateway(mailSender)
        val malformedMessage = message.copy(recipientEmail = "not-an-email-@@@")

        val failure =
            assertFailsWith<EmailDeliveryException> { gateway.send(malformedMessage) }

        assertEquals(IntegrationFailureKind.REJECTED, failure.kind)
    }

    private fun assertFailure(
        failure: RuntimeException,
        kind: IntegrationFailureKind,
    ) {
        val gateway = gateway(FakeJavaMailSender(failure))

        assertEquals(kind, assertFailsWith<EmailDeliveryException> { gateway.send(message) }.kind)
    }

    private fun gateway(mailSender: FakeJavaMailSender) =
        SpringMailEmailGateway(
            mailSender,
            renderer,
            properties,
            ExternalIntegration(
                "smtp",
                ImmediateCircuitBreakers(),
                Bulkhead.ofDefaults("smtp"),
                SimpleMeterRegistry(),
                SmtpFailures::classify,
            ),
        )

    private class FakeJavaMailSender(
        private val failure: RuntimeException? = null,
    ) : JavaMailSenderImpl() {
        override fun createMimeMessage(): MimeMessage =
            MimeMessage(jakarta.mail.Session.getDefaultInstance(java.util.Properties()))

        override fun send(mimeMessage: MimeMessage) {
            failure?.let { throw it }
            // Mirrors JavaMailSenderImpl.doSend(), which calls saveChanges() before handing the
            // message to Transport — that lazily generates the Message-ID header this gateway
            // reads back into the delivery receipt. Overriding send() bypasses that real
            // implementation, so the fake must emulate this one observable side effect.
            mimeMessage.saveChanges()
        }
    }
}
