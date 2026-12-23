package com.finaxis.platform.common.outbox

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestConstructor
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class OutboxMaintenanceIntegrationTests(
    private val retention: OutboxRetentionJob,
    private val startupCheck: OutboxHandlerStartupCheck,
    private val jdbc: JdbcClient,
) {
    @Test
    fun `only a record completed before the retention is deleted`() {
        val key = "retention-${uuidV7()}"
        insert(key, "OLD", "COMPLETED", ageInDays = 8)
        insert(key, "RECENT", "COMPLETED", ageInDays = 6)
        insert(key, "FAILED", "FAILED", ageInDays = 30)
        insert(key, "WAITING", "NEW", ageInDays = 30)

        retention.run()

        assertEquals(
            setOf("RECENT", "FAILED", "WAITING"),
            jdbc
                .sql("SELECT payload FROM outbox_record WHERE record_key = ?")
                .param(key)
                .query(String::class.java)
                .set(),
        )
        jdbc.sql("DELETE FROM outbox_record WHERE record_key = ?").param(key).update()
    }

    @Test
    fun `a start is refused while a waiting record names a handler this release lacks`() {
        val key = "stranded-${uuidV7()}"
        insert(key, "a", "NEW", handlerId = "gone.handler")
        try {
            val refusal =
                assertFailsWith<IllegalStateException> {
                    startupCheck.afterSingletonsInstantiated()
                }
            assertTrue("gone.handler" in refusal.message.orEmpty())
        } finally {
            jdbc.sql("DELETE FROM outbox_record WHERE record_key = ?").param(key).update()
        }
    }

    @Test
    fun `finished records of a removed handler do not stop a start`() {
        val key = "finished-${uuidV7()}"
        insert(key, "a", "COMPLETED", handlerId = "gone.handler")
        insert(key, "b", "FAILED", handlerId = "gone.handler")
        insert(key, "c", "NEW", handlerId = "lifecycle.welcome-member")

        startupCheck.afterSingletonsInstantiated()

        jdbc.sql("DELETE FROM outbox_record WHERE record_key = ?").param(key).update()
    }

    private fun insert(
        key: String,
        payload: String,
        status: String,
        ageInDays: Int = 0,
        handlerId: String = "lifecycle.welcome-member",
    ) {
        jdbc
            .sql(
                """
                INSERT INTO outbox_record (id, status, record_key, record_type, payload, created_at,
                                           completed_at, failure_count, next_retry_at,
                                           partition_no, handler_id)
                VALUES (:id, :status, :key, 'test', :payload, now() - make_interval(days => :age),
                        CASE WHEN :status = 'COMPLETED'
                             THEN now() - make_interval(days => :age) END,
                        0, now(), 0, :handler)
                """.trimIndent(),
            ).param("id", uuidV7().toString())
            .param("status", status)
            .param("key", key)
            .param("payload", payload)
            .param("age", ageInDays)
            .param("handler", handlerId)
            .update()
    }
}
