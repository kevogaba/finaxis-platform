package com.finaxis.platform.shares.adapter.inbound.outbox

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.jobs.deterministicJobId
import com.finaxis.platform.shares.domain.DividendComputationRequested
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

class ShareOutboxHandlersTests {
    private val storage =
        InMemoryStorageProvider().apply { setJobMapper(JobMapper(Jackson3JsonMapper())) }
    private val handlers = ShareOutboxHandlers(JobRequestScheduler(storage, emptyList()))
    private val organisationId = uuidV7()
    private val declarationId = uuidV7()

    @Test
    fun `a run dispatched twice queues one computation and the next run another`() {
        repeat(2) { handlers.computeDividend(request(1)) }
        assertEquals(1L, storage.jobStats.enqueued)
        storage.getJobById(deterministicJobId("dividend-computation:$declarationId:1"))

        handlers.computeDividend(request(2))
        assertEquals(2L, storage.jobStats.enqueued)
    }

    @Test
    fun `the handler keeps its stored id and is registered for the native image`() {
        val method =
            ShareOutboxHandlers::class.java.declaredMethods.single {
                it.isAnnotationPresent(OutboxHandler::class.java)
            }
        val hints =
            RuntimeHints().also { ShareOutboxHints().registerHints(it, javaClass.classLoader) }

        assertEquals("shares.compute-dividend", method.getAnnotation(OutboxHandler::class.java).id)
        assertTrue(RuntimeHintsPredicates.reflection().onMethodInvocation(method).test(hints))
        assertTrue(
            RuntimeHintsPredicates
                .reflection()
                .onType(DividendComputationRequested::class.java)
                .withMemberCategory(MemberCategory.INVOKE_DECLARED_CONSTRUCTORS)
                .test(hints),
        )
    }

    private fun request(run: Int) = DividendComputationRequested(organisationId, declarationId, run)
}
