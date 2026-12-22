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
 * A test context that runs no broker must not try to publish: the publisher would dial
 * `localhost`, where nothing listens on a CI runner, and bury a real failure under connection
 * errors.
 */
@Import(PostgresTestConfiguration::class, BrokerlessHandlerConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class BrokerlessOutboxIntegrationTests(
    private val jdbcTemplate: JdbcTemplate,
    private val outbox: Outbox,
    private val transactionTemplate: TransactionTemplate,
) {
    @Test
    fun `an outbox record is left unpublished when the context runs no broker`() {
        val recordKey = "brokerless-${uuidV7()}"
        transactionTemplate.executeWithoutResult {
            outbox.schedule(
                Unpublished(recordKey),
                recordKey,
            )
        }

        // Longer than the broker contexts' 200ms poll, so a running poller would have taken it.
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
private class BrokerlessHandlerConfiguration {
    @Bean
    fun brokerlessOutboxHandler(): BrokerlessOutboxHandler = BrokerlessOutboxHandler()
}

private class BrokerlessOutboxHandler {
    @OutboxHandler
    fun handle(payload: Unpublished) {
        check(payload.key.isNotBlank())
    }
}

private data class Unpublished(
    val key: String,
)
