package com.finaxis.platform.payments.adapter.inbound.outbox

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.jobs.deterministicJobId
import com.finaxis.platform.payments.domain.CheckoffCreditingRequested
import com.finaxis.platform.payments.domain.CheckoffRemittanceUploaded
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
    fun `a file is read once, and crediting is asked for again under the row's next version`() {
        val organisation = uuidV7()
        val remittance = uuidV7()
        repeat(2) {
            handlers.read(CheckoffRemittanceUploaded(organisation, remittance))
            handlers.credit(CheckoffCreditingRequested(organisation, remittance, 3))
        }
        handlers.credit(CheckoffCreditingRequested(organisation, remittance, 4))

        assertEquals(3L, storage.jobStats.enqueued)
    }

    @Test
    fun `the handlers keep their stored ids and are registered for the native image`() {
        val methods =
            CheckoffOutboxHandlers::class.java.declaredMethods.filter {
                it.isAnnotationPresent(OutboxHandler::class.java)
            }
        val hints =
            RuntimeHints().also { CheckoffOutboxHints().registerHints(it, javaClass.classLoader) }

        assertEquals(
            setOf(
                "payments.build-checkoff-schedule",
                "payments.read-checkoff-remittance",
                "payments.credit-checkoff-remittance",
            ),
            methods.map { it.getAnnotation(OutboxHandler::class.java).id }.toSet(),
        )
        methods.forEach { method ->
            assertTrue(RuntimeHintsPredicates.reflection().onMethodInvocation(method).test(hints))
            assertTrue(
                RuntimeHintsPredicates
                    .reflection()
                    .onType(method.parameterTypes.single())
                    .withMemberCategory(MemberCategory.INVOKE_DECLARED_CONSTRUCTORS)
                    .test(hints),
            )
        }
    }
}
