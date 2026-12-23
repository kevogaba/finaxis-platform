package com.finaxis.platform.common.datakeys.adapter.inbound.outbox

import com.finaxis.platform.common.datakeys.TenantDataKeyRotated
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.jobs.deterministicJobId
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

class DataKeyOutboxHandlersTests {
    private val storage =
        InMemoryStorageProvider().apply { setJobMapper(JobMapper(Jackson3JsonMapper())) }
    private val handlers = DataKeyOutboxHandlers(JobRequestScheduler(storage, emptyList()))
    private val organisationId = uuidV7()

    @Test
    fun `a rotation dispatched twice queues one re-key and the next rotation another`() {
        repeat(2) { handlers.rekeyTenant(TenantDataKeyRotated(organisationId, 2)) }
        assertEquals(1L, storage.jobStats.enqueued)
        storage.getJobById(deterministicJobId("tenant-data-rekey:$organisationId:2"))

        handlers.rekeyTenant(TenantDataKeyRotated(organisationId, 3))
        assertEquals(2L, storage.jobStats.enqueued)
    }

    @Test
    fun `the handler keeps its stored id and is registered for the native image`() {
        val method =
            DataKeyOutboxHandlers::class.java.declaredMethods.single {
                it.isAnnotationPresent(OutboxHandler::class.java)
            }
        val hints =
            RuntimeHints().also { DataKeyOutboxHints().registerHints(it, javaClass.classLoader) }

        assertEquals("data-keys.rekey-tenant", method.getAnnotation(OutboxHandler::class.java).id)
        assertTrue(RuntimeHintsPredicates.reflection().onMethodInvocation(method).test(hints))
        assertTrue(
            RuntimeHintsPredicates
                .reflection()
                .onType(TenantDataKeyRotated::class.java)
                .withMemberCategory(MemberCategory.INVOKE_DECLARED_CONSTRUCTORS)
                .test(hints),
        )
    }
}
