package com.finaxis.platform.common.outbox

import io.namastack.outbox.handler.registry.OutboxHandlerRegistry
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component

/**
 * Refuses to start while a waiting outbox record names a handler this release does not have
 * (ADR 0063, "Switching over"). Namastack would try such a record until its retries ran out and
 * leave it `FAILED`, so the work it stands for, an administrator or an email, would be lost with
 * only a log line. It is found instead while the previous release can still be started again.
 */
@Component
class OutboxHandlerStartupCheck(
    private val jdbc: JdbcClient,
    private val handlers: OutboxHandlerRegistry,
) : SmartInitializingSingleton {
    override fun afterSingletonsInstantiated() {
        val stranded =
            jdbc
                .sql("SELECT DISTINCT handler_id FROM outbox_record WHERE status = 'NEW'")
                .query(String::class.java)
                .list()
                .filterNotNull()
                .filter { handlers.getHandlerById(it) == null }
        check(stranded.isEmpty()) {
            "Outbox records are waiting for handlers this release does not have: $stranded. " +
                "Start the previous release and let it finish them; see " +
                "docs/operations/background-jobs.md."
        }
    }
}
