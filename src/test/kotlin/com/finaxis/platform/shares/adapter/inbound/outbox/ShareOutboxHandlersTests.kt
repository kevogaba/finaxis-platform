package com.finaxis.platform.shares.adapter.inbound.outbox

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.jobs.deterministicJobId
import com.finaxis.platform.shares.domain.DividendApproved
import com.finaxis.platform.shares.domain.DividendComputationRequested
import com.finaxis.platform.shares.domain.DividendPayoutRequested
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
    fun `an approval dispatched twice queues one posting`() {
        repeat(2) { handlers.postDividend(DividendApproved(organisationId, declarationId)) }

        assertEquals(1L, storage.jobStats.enqueued)
        storage.getJobById(deterministicJobId("dividend-posting:$declarationId"))
    }

    @Test
    fun `a payout dispatched twice queues one job and asking again another`() {
        val first = payout()
        repeat(2) { handlers.payDividendOut(first) }
        assertEquals(1L, storage.jobStats.enqueued)
        storage.getJobById(deterministicJobId("dividend-payout:${first.requestId}"))

        handlers.payDividendOut(payout())
        assertEquals(2L, storage.jobStats.enqueued)
    }

    @Test
    fun `the handlers keep their stored ids and are registered for the native image`() {
        val methods =
            ShareOutboxHandlers::class.java.declaredMethods.filter {
                it.isAnnotationPresent(OutboxHandler::class.java)
            }
        val hints =
            RuntimeHints().also { ShareOutboxHints().registerHints(it, javaClass.classLoader) }

        assertEquals(
            setOf("shares.compute-dividend", "shares.post-dividend", "shares.pay-dividend-out"),
            methods.map { it.getAnnotation(OutboxHandler::class.java).id }.toSet(),
        )
        methods.forEach {
            assertTrue(RuntimeHintsPredicates.reflection().onMethodInvocation(it).test(hints))
        }
        listOf(
            DividendComputationRequested::class.java,
            DividendApproved::class.java,
            DividendPayoutRequested::class.java,
        ).forEach {
            assertTrue(
                RuntimeHintsPredicates
                    .reflection()
                    .onType(it)
                    .withMemberCategory(MemberCategory.INVOKE_DECLARED_CONSTRUCTORS)
                    .test(hints),
            )
        }
    }

    private fun payout() =
        DividendPayoutRequested(organisationId, declarationId, uuidV7(), uuidV7())

    private fun request(run: Int) = DividendComputationRequested(organisationId, declarationId, run)
}
