package com.finaxis.platform

import com.finaxis.platform.common.id.uuidV7
import io.namastack.outbox.Outbox
import io.namastack.outbox.annotation.OutboxHandler
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.support.TransactionTemplate
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A test context that did not ask for dispatch must not start any: the jobs and emails would run
 * behind whatever the test is about.
 */
@Import(PostgresTestConfiguration::class, UndispatchedHandlerConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class UndispatchedOutboxIntegrationTests(
    private val jdbcTemplate: JdbcTemplate,
    private val outbox: Outbox,
    private val transactionTemplate: TransactionTemplate,
) {
    @Test
    fun `an outbox record is left waiting when the context asked for no dispatch`() {
        val recordKey = "undispatched-${uuidV7()}"
        transactionTemplate.executeWithoutResult {
            outbox.schedule(
                Waiting(recordKey),
                recordKey,
            )
        }

        // Longer than the 200ms poll, so a running poller would have taken it.
        Thread.sleep(POLL_WINDOW_MILLIS)

        val rows =
            jdbcTemplate.queryForList(
                "SELECT status, failure_count FROM outbox_record WHERE record_key = ?",
                recordKey,
            )
        assertEquals(
            listOf(mapOf("status" to "NEW", "failure_count" to 0)),
            rows.map { it.toMap() },
        )
    }

    private companion object {
        const val POLL_WINDOW_MILLIS = 2_000L
    }
}

@TestConfiguration(proxyBeanMethods = false)
private class UndispatchedHandlerConfiguration {
    @Bean
    fun undispatchedOutboxHandler(): UndispatchedOutboxHandler = UndispatchedOutboxHandler()
}

private class UndispatchedOutboxHandler {
    @OutboxHandler
    fun handle(payload: Waiting) {
        check(payload.key.isNotBlank())
    }
}

private data class Waiting(
    val key: String,
)
