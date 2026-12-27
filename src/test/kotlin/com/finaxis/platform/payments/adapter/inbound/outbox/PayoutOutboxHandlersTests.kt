package com.finaxis.platform.payments.adapter.inbound.outbox

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.jobs.deterministicJobId
import com.finaxis.platform.payments.domain.PayoutBatchApproved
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

class PayoutOutboxHandlersTests {
    private val storage =
        InMemoryStorageProvider().apply { setJobMapper(JobMapper(Jackson3JsonMapper())) }
    private val handlers = PayoutOutboxHandlers(JobRequestScheduler(storage, emptyList()))

    @Test
    fun `an approval dispatched twice queues one posting`() {
        val batch = uuidV7()
        repeat(2) { handlers.issue(PayoutBatchApproved(uuidV7(), batch)) }

        assertEquals(1L, storage.jobStats.enqueued)
        storage.getJobById(deterministicJobId("payout-batch-issue:$batch"))
    }

    @Test
    fun `the handler keeps its stored id and is registered for the native image`() {
        val method =
            PayoutOutboxHandlers::class.java.declaredMethods.single {
                it.isAnnotationPresent(OutboxHandler::class.java)
            }
        val hints =
            RuntimeHints().also { PayoutOutboxHints().registerHints(it, javaClass.classLoader) }

        assertEquals(
            "payments.issue-payout-batch",
            method.getAnnotation(OutboxHandler::class.java).id,
        )
        assertTrue(RuntimeHintsPredicates.reflection().onMethodInvocation(method).test(hints))
        assertTrue(
            RuntimeHintsPredicates
                .reflection()
                .onType(PayoutBatchApproved::class.java)
                .withMemberCategory(MemberCategory.INVOKE_DECLARED_CONSTRUCTORS)
                .test(hints),
        )
    }
}
