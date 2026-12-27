package com.finaxis.platform.payments.adapter.inbound.outbox

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.jobs.deterministicJobId
import com.finaxis.platform.payments.domain.StatementMatchingRequested
import com.finaxis.platform.payments.domain.StatementUploaded
import io.namastack.outbox.annotation.OutboxHandler
import org.jobrunr.jobs.mappers.JobMapper
import org.jobrunr.scheduling.JobRequestScheduler
import org.jobrunr.storage.InMemoryStorageProvider
import org.jobrunr.utils.mapper.jackson3.Jackson3JsonMapper
import org.junit.jupiter.api.Test
import org.springframework.aot.hint.MemberCategory
import org.springframework.aot.hint.RuntimeHints
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StatementOutboxHandlersTests {
    private val storage =
        InMemoryStorageProvider().apply { setJobMapper(JobMapper(Jackson3JsonMapper())) }
    private val handlers = StatementOutboxHandlers(JobRequestScheduler(storage, emptyList()))

    @Test
    fun `an event dispatched twice queues one job, and the next request its own`() {
        val organisation = uuidV7()
        val import = uuidV7()
        repeat(2) {
            handlers.read(StatementUploaded(organisation, import))
            handlers.match(StatementMatchingRequested(organisation, import, 1))
        }
        handlers.match(StatementMatchingRequested(organisation, import, 2))

        assertEquals(3L, storage.jobStats.enqueued)
        storage.getJobById(deterministicJobId("statement-read:$import"))
        storage.getJobById(deterministicJobId("statement-match:$import:2"))
    }

    @Test
    fun `the handlers keep their stored ids and are registered for the native image`() {
        val methods =
            StatementOutboxHandlers::class.java.declaredMethods.filter {
                it.isAnnotationPresent(OutboxHandler::class.java)
            }
        val hints =
            RuntimeHints().also { StatementOutboxHints().registerHints(it, javaClass.classLoader) }

        assertEquals(
            setOf("payments.read-statement", "payments.match-statement"),
            methods.map { it.getAnnotation(OutboxHandler::class.java).id }.toSet(),
        )
        methods.forEach {
            assertTrue(RuntimeHintsPredicates.reflection().onMethodInvocation(it).test(hints))
        }
        listOf(StatementUploaded::class.java, StatementMatchingRequested::class.java).forEach {
            assertTrue(
                RuntimeHintsPredicates
                    .reflection()
                    .onType(it)
                    .withMemberCategory(MemberCategory.INVOKE_DECLARED_CONSTRUCTORS)
                    .test(hints),
            )
        }
    }
}
