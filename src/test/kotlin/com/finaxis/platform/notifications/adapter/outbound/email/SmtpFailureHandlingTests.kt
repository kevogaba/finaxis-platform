package com.finaxis.platform.notifications.adapter.outbound.email

import com.finaxis.platform.common.integration.IntegrationFailureKind
import jakarta.mail.internet.MimeMessage
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.mail.MailException
import org.springframework.mail.javamail.JavaMailSenderImpl
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.test.assertEquals

/**
 * The real mail sender against a local SMTP server that answers one command as the test asks: what
 * each failure becomes.
 */
class SmtpFailureHandlingTests {
    private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())

    @AfterEach
    fun stop() = server.close()

    @ParameterizedTest
    @CsvSource(
        "AUTH, 535 5.7.8 login refused, MISCONFIGURED",
        "MAIL, 550 5.7.1 sender refused, MISCONFIGURED",
        "MAIL, 451 4.3.0 try later, UNAVAILABLE",
        "RCPT, 550 5.1.1 no such user, REJECTED",
        "RCPT, 450 4.2.0 greylisted, UNAVAILABLE",
        "DATA, 554 5.6.0 refused, REJECTED",
        "END, 554 5.7.1 content refused, REJECTED",
        "END, 452 4.3.1 no space, UNAVAILABLE",
    )
    fun `a refused command has the kind of its reply`(
        command: String,
        reply: String,
        kind: IntegrationFailureKind,
    ) {
        serve(command) { reply }

        assertEquals(kind, failureKind())
    }

    @Test
    fun `a message whose answer never comes has an unknown outcome`() {
        serve("END") {
            Thread.sleep(SLOW_MILLIS)
            "250 too late"
        }

        assertEquals(IntegrationFailureKind.OUTCOME_UNKNOWN, failureKind())
    }

    // The drop reaches the client as an end of stream or as a reset, whichever comes first.
    @RepeatedTest(10)
    fun `a connection dropped after the message has an unknown outcome`() {
        serve("END") { null }

        assertEquals(IntegrationFailureKind.OUTCOME_UNKNOWN, failureKind())
    }

    @Test
    fun `a server that is down is unavailable`() {
        server.close()

        assertEquals(IntegrationFailureKind.UNAVAILABLE, failureKind())
    }

    private fun failureKind(): IntegrationFailureKind =
        SmtpFailures.classify(assertThrows<MailException> { sender().send(::prepare) }).kind

    private fun prepare(message: MimeMessage) {
        message.setFrom("no-reply@example.test")
        message.setRecipients(jakarta.mail.Message.RecipientType.TO, "member@example.test")
        message.subject = "Hello"
        message.setText("Hello")
    }

    private fun sender() =
        JavaMailSenderImpl().apply {
            host = server.inetAddress.hostAddress
            port = server.localPort
            username = "user"
            password = "not-a-secret"
            javaMailProperties["mail.smtp.auth"] = "true"
            javaMailProperties["mail.smtp.auth.mechanisms"] = "PLAIN"
            javaMailProperties["mail.smtp.connectiontimeout"] = "500"
            javaMailProperties["mail.smtp.timeout"] = "500"
        }

    /** Accepts one mail, except that [command] gets [reply]; a null reply drops the connection. */
    private fun serve(
        command: String,
        reply: () -> String?,
    ) {
        Thread.ofVirtual().start {
            server.accept().use { socket ->
                // The client hangs up on a failure, which is all this server needs to know.
                runCatching { converse(socket, command, reply) }.getOrDefault(Unit)
            }
        }
    }

    private fun converse(
        socket: Socket,
        command: String,
        reply: () -> String?,
    ) {
        val lines = socket.getInputStream().bufferedReader()
        val out = socket.getOutputStream()

        fun say(line: String) {
            out.write("$line\r\n".toByteArray())
            out.flush()
        }
        var verb: String? = "CONNECT"
        while (verb != null) {
            val answer = (if (verb == command) reply() else REPLIES[verb] ?: "250 ok") ?: break
            say(answer)
            verb =
                if (verb == "DATA" && command != "DATA") {
                    lines.lineSequence().firstOrNull { it == "." }?.let { "END" }
                } else {
                    lines.readLine()?.substringBefore(' ')?.uppercase()
                }
        }
    }

    private companion object {
        const val SLOW_MILLIS = 1_500L
        val REPLIES =
            mapOf(
                "CONNECT" to "220 ready",
                "EHLO" to "250-local\r\n250 AUTH PLAIN",
                "AUTH" to "235 welcome",
                "DATA" to "354 go on",
            )
    }
}
