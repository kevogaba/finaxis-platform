package com.finaxis.platform.deposits.adapter.inbound.outbox

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.jobs.deterministicJobId
import com.finaxis.platform.deposits.domain.InterestApproved
import com.finaxis.platform.deposits.domain.InterestDeclared
import com.finaxis.platform.deposits.domain.InterestPaymentRequested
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

class DepositOutboxHandlersTests {
    private val storage =
        InMemoryStorageProvider().apply { setJobMapper(JobMapper(Jackson3JsonMapper())) }
    private val handlers = DepositOutboxHandlers(JobRequestScheduler(storage, emptyList()))
    private val organisationId = uuidV7()
    private val declarationId = uuidV7()

    @Test
    fun `a declaration and its approval dispatched twice queue one job each`() {
        repeat(2) { handlers.computeInterest(InterestDeclared(organisationId, declarationId)) }
        assertEquals(1L, storage.jobStats.enqueued)
        storage.getJobById(deterministicJobId("deposit-interest-computation:$declarationId"))

        repeat(2) { handlers.postInterest(InterestApproved(organisationId, declarationId)) }
        assertEquals(2L, storage.jobStats.enqueued)
        storage.getJobById(deterministicJobId("deposit-interest-posting:$declarationId"))
    }

    @Test
    fun `a payment dispatched twice queues one job and asking again another`() {
        val first = payment()
        repeat(2) { handlers.payInterest(first) }
        assertEquals(1L, storage.jobStats.enqueued)
        storage.getJobById(deterministicJobId("deposit-interest-payment:${first.requestId}"))

        handlers.payInterest(payment())
        assertEquals(2L, storage.jobStats.enqueued)
    }

    @Test
    fun `the handlers keep their stored ids and are registered for the native image`() {
        val methods =
            DepositOutboxHandlers::class.java.declaredMethods.filter {
                it.isAnnotationPresent(OutboxHandler::class.java)
            }
        val hints =
            RuntimeHints().also { DepositOutboxHints().registerHints(it, javaClass.classLoader) }

        assertEquals(
            setOf(
                "deposits.compute-interest",
                "deposits.post-interest",
                "deposits.pay-interest",
            ),
            methods.map { it.getAnnotation(OutboxHandler::class.java).id }.toSet(),
        )
        methods.forEach {
            assertTrue(RuntimeHintsPredicates.reflection().onMethodInvocation(it).test(hints))
        }
        listOf(
            InterestDeclared::class.java,
            InterestApproved::class.java,
            InterestPaymentRequested::class.java,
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

    private fun payment() =
        InterestPaymentRequested(organisationId, declarationId, uuidV7(), uuidV7())
}
