package com.finaxis.platform.payments.adapter.inbound.outbox

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.jobs.deterministicJobId
import com.finaxis.platform.payments.domain.CheckoffScheduleRequested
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

class CheckoffOutboxHandlersTests {
    private val storage =
        InMemoryStorageProvider().apply { setJobMapper(JobMapper(Jackson3JsonMapper())) }
    private val handlers = CheckoffOutboxHandlers(JobRequestScheduler(storage, emptyList()))

    @Test
    fun `a request dispatched twice queues one job, and the next request its own`() {
        val organisation = uuidV7()
        val cycle = uuidV7()
        repeat(2) { handlers.build(CheckoffScheduleRequested(organisation, cycle, 1)) }
        handlers.build(CheckoffScheduleRequested(organisation, cycle, 2))

        assertEquals(2L, storage.jobStats.enqueued)
        storage.getJobById(deterministicJobId("checkoff-schedule:$cycle:1"))
    }

    @Test
    fun `the handler keeps its stored id and is registered for the native image`() {
        val method =
            CheckoffOutboxHandlers::class.java.declaredMethods.single {
                it.isAnnotationPresent(OutboxHandler::class.java)
            }
        val hints =
            RuntimeHints().also { CheckoffOutboxHints().registerHints(it, javaClass.classLoader) }

        assertEquals(
            "payments.build-checkoff-schedule",
            method.getAnnotation(OutboxHandler::class.java).id,
        )
        assertTrue(RuntimeHintsPredicates.reflection().onMethodInvocation(method).test(hints))
        assertTrue(
            RuntimeHintsPredicates
                .reflection()
                .onType(CheckoffScheduleRequested::class.java)
                .withMemberCategory(MemberCategory.INVOKE_DECLARED_CONSTRUCTORS)
                .test(hints),
        )
    }
}
