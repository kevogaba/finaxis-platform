package com.finaxis.platform.lifecycle

import com.finaxis.platform.TestcontainersConfiguration
import com.finaxis.platform.common.transitions.OutboxEvent
import com.finaxis.platform.common.transitions.SpringTransitionEventPublisher
import com.finaxis.platform.common.transitions.TransitionEvent
import com.finaxis.platform.common.transitions.TransitionEventPublisher
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.domain.OrganisationActivated
import io.namastack.outbox.OutboxRecordRepository
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.test.context.TestConstructor
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * Proves the outbox guarantee itself: when the transaction that publishes an [OutboxEvent] fails
 * before it commits, neither the record nor the change that raised it survives. It approves a real
 * tenant, whose activation publishes [OrganisationActivated], and fails it just after the event was
 * recorded.
 */
@Import(TestcontainersConfiguration::class, FailingAfterPublishConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class OutboxTransactionRollbackIntegrationTests(
    organisationProvisioningService: OrganisationProvisioningService,
    private val failAfterPublish: FailAfterPublish,
    private val outboxRecords: OutboxRecordRepository,
    private val dsl: DSLContext,
) {
    private val fixture = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)

    @Test
    fun `a failed transaction leaves neither its outbox record nor its change`() {
        failAfterPublish.armed = true
        try {
            assertFailsWith<IllegalStateException> {
                fixture.createActiveOrganisation("rollback", LOCAL_USER_ID)
            }
        } finally {
            failAfterPublish.armed = false
        }

        val organisationId = requireNotNull(failAfterPublish.organisationId)
        val records =
            outboxRecords.findCompletedRecords() +
                outboxRecords.findPendingRecords() +
                outboxRecords.findFailedRecords()
        assertFalse(records.any { it.payload == OrganisationActivated(organisationId) })
        assertEquals(
            "PENDING_APPROVAL",
            dsl
                .select(ORGANISATION.STATUS)
                .from(ORGANISATION)
                .where(ORGANISATION.ID.eq(organisationId))
                .fetchOne(ORGANISATION.STATUS),
        )
    }

    private companion object {
        val LOCAL_USER_ID: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
    }
}

/** Publishes every event for real, then fails the activation it was told to fail. */
class FailAfterPublish(
    private val delegate: SpringTransitionEventPublisher,
) : TransitionEventPublisher {
    @Volatile var armed = false

    @Volatile var organisationId: UUID? = null

    override fun publish(event: TransitionEvent) {
        delegate.publish(event)
        if (armed && event is OrganisationActivated) {
            organisationId = event.organisationId
            error("Simulated failure after the event was recorded.")
        }
    }
}

@TestConfiguration(proxyBeanMethods = false)
class FailingAfterPublishConfiguration {
    @Bean
    @Primary
    fun failAfterPublish(delegate: SpringTransitionEventPublisher): FailAfterPublish =
        FailAfterPublish(delegate)
}
