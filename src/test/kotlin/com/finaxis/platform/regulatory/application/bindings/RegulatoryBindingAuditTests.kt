package com.finaxis.platform.regulatory.application.bindings

import com.finaxis.platform.common.audit.AuditEvent
import com.finaxis.platform.common.audit.AuditEventRepository
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.regulatory.domain.OrganisationRegulatoryBinding
import com.finaxis.platform.regulatory.domain.RegulatoryBindingAuditActions
import com.finaxis.platform.regulatory.domain.RegulatoryBindingStatus
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.never
import org.mockito.kotlin.spy
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.dao.DataAccessResourceFailureException
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The HIGH audit rows of a tenant's regulatory binding (#512, decision N): each act has its own
 * typed writer, every row is written under the tenant's organisation, the metadata keys are a
 * closed set, no row holds a reason's text, and a refusal is recorded through
 * `recordIndependently` with the stable code as its reason.
 */
class RegulatoryBindingAuditTests {
    private val repository = CapturingAuditEventRepository()
    private val auditService =
        spy(
            AuditService(
                repository,
                Clock.fixed(Instant.parse("2053-01-01T08:00:00Z"), ZoneOffset.UTC),
            ),
        )
    private val audit = RegulatoryBindingAudit(auditService)
    private val organisation = uuidV7()
    private val actor = uuidV7()
    private val predecessor = uuidV7()

    @Test
    fun `a request is a HIGH success row under the tenant, naming its pack and origin`() {
        val binding = binding(status = RegulatoryBindingStatus.PENDING_APPROVAL)

        audit.requested(actor, binding, PACK_CODE, BindingOrigin.TENANT_DRAFT)

        val event = repository.events.single()
        assertEquals(RegulatoryBindingAuditActions.REQUEST, event.action)
        assertEquals(organisation.toString(), event.tenantId)
        assertEquals(RegulatoryBindingAuditActions.ENTITY_TYPE, event.resourceType)
        assertEquals(binding.id.toString(), event.resourceId)
        assertEquals(AuditOutcome.SUCCESS, event.outcome)
        assertEquals(AuditSeverity.HIGH, event.severity)
        assertEquals(setOf("bindingId", "packId", "packCode", "origin"), event.metadata.keys)
        assertEquals(PACK_CODE, event.metadata["packCode"])
        assertEquals("TENANT_DRAFT", event.metadata["origin"])
        assertNull(event.reason)
        assertNull(event.subjectUserId)
    }

    @Test
    fun `an approval names the date the binding took effect and its predecessor`() {
        val binding = binding(effectiveFrom = FROM, status = RegulatoryBindingStatus.ACTIVE)

        audit.approved(actor, binding, PACK_CODE, BindingOrigin.CHANGE_REQUEST, predecessor)

        val event = repository.events.single()
        assertEquals(RegulatoryBindingAuditActions.APPROVE, event.action)
        assertEquals(AuditOutcome.SUCCESS, event.outcome)
        assertEquals("01-01-2053", event.metadata["effectiveFrom"])
        assertEquals(predecessor.toString(), event.metadata["predecessorBindingId"])
        assertEquals("CHANGE_REQUEST", event.metadata["origin"])
        assertEquals(
            setOf(
                "bindingId",
                "packId",
                "packCode",
                "origin",
                "effectiveFrom",
                "predecessorBindingId",
            ),
            event.metadata.keys,
        )
    }

    @Test
    fun `an initial approval with no predecessor names no predecessor`() {
        audit.approved(
            actor,
            binding(effectiveFrom = FROM, status = RegulatoryBindingStatus.ACTIVE),
            PACK_CODE,
            BindingOrigin.TENANT_DRAFT,
            predecessorId = null,
        )

        val event = repository.events.single()
        assertFalse(event.metadata.containsKey("predecessorBindingId"))
        assertEquals("01-01-2053", event.metadata["effectiveFrom"])
    }

    @Test
    fun `a rejection carries the length of its reason and never the reason`() {
        audit.rejected(
            actor,
            binding(status = RegulatoryBindingStatus.REJECTED),
            PACK_CODE,
            BindingOrigin.CHANGE_REQUEST,
            reasonLength = 42,
        )

        val event = repository.events.single()
        assertEquals(RegulatoryBindingAuditActions.REJECT, event.action)
        assertEquals(42, event.metadata["reasonLength"])
        assertNull(event.reason)
        assertEquals(
            setOf("bindingId", "packId", "packCode", "origin", "reasonLength"),
            event.metadata.keys,
        )
        assertNoFreeText(event)
    }

    @Test
    fun `a withdrawal is a draft's and names no effective date`() {
        audit.withdrawn(actor, binding(status = RegulatoryBindingStatus.WITHDRAWN), PACK_CODE)

        val event = repository.events.single()
        assertEquals(RegulatoryBindingAuditActions.WITHDRAW, event.action)
        assertEquals(AuditOutcome.SUCCESS, event.outcome)
        assertEquals("TENANT_DRAFT", event.metadata["origin"])
        assertFalse(event.metadata.containsKey("effectiveFrom"))
    }

    @Test
    fun `a refusal is a DENIED HIGH row recorded independently, with its code as the reason`() {
        val bindingId = uuidV7()

        audit.refused(
            RegulatoryBindingAct.APPROVE,
            actor,
            organisation,
            RegulatoryBindingErrors.BINDING_CHECKER_IS_REQUESTER,
            bindingId = bindingId,
        )

        verify(auditService).recordIndependently(any())
        verify(auditService, never()).record(any())
        val event = repository.events.single()
        assertEquals(RegulatoryBindingAuditActions.APPROVE, event.action)
        assertEquals(AuditOutcome.DENIED, event.outcome)
        assertEquals(AuditSeverity.HIGH, event.severity)
        assertEquals(RegulatoryBindingErrors.BINDING_CHECKER_IS_REQUESTER, event.reason)
        assertEquals(organisation.toString(), event.tenantId)
        assertEquals(bindingId.toString(), event.resourceId)
        assertTrue(event.metadata.isEmpty())
    }

    @Test
    fun `a refusal whose audit write fails is logged and swallowed, so the named refusal stands`() {
        doThrow(DataAccessResourceFailureException("connection lost"))
            .whenever(auditService)
            .recordIndependently(any())

        audit.refused(
            RegulatoryBindingAct.APPROVE,
            actor,
            organisation,
            RegulatoryBindingErrors.BINDING_CHECKER_IS_REQUESTER,
        )

        verify(auditService).recordIndependently(any())
        assertTrue(repository.events.isEmpty())
    }

    @Test
    fun `a refusal before any binding existed has no resource`() {
        audit.refused(
            RegulatoryBindingAct.REQUEST,
            actor,
            organisation,
            RegulatoryBindingErrors.MARKET_NOT_DEPLOYED,
        )

        val event = repository.events.single()
        assertEquals(RegulatoryBindingAuditActions.REQUEST, event.action)
        assertNull(event.resourceId)
        assertTrue(event.metadata.isEmpty())
    }

    @Test
    fun `a refusal whose code is a sentence is refused and writes nothing`() {
        assertThrows<IllegalArgumentException> {
            audit.refused(
                RegulatoryBindingAct.REJECT,
                actor,
                organisation,
                "The reason was: a sentence with spaces.",
            )
        }

        assertTrue(repository.events.isEmpty())
    }

    @Test
    fun `a system actor's refusal is recorded as a SYSTEM row`() {
        audit.refused(
            RegulatoryBindingAct.REQUEST,
            SystemActor.ID,
            organisation,
            RegulatoryBindingErrors.BINDING_SYSTEM_ACTOR,
        )

        assertEquals("SYSTEM", repository.events.single().actorType)
    }

    /** Asserts that no free text reached a field of the row: a reason, a before or after. */
    private fun assertNoFreeText(event: AuditEvent) {
        assertNull(event.reason)
        assertNull(event.before)
        assertNull(event.after)
    }

    private fun binding(
        effectiveFrom: LocalDate? = null,
        status: RegulatoryBindingStatus,
    ): OrganisationRegulatoryBinding =
        OrganisationRegulatoryBinding(
            id = uuidV7(),
            organisationId = organisation,
            packId = uuidV7(),
            effectiveFrom = effectiveFrom,
            effectiveTo = null,
            status = status,
            requestedBy = actor,
            approvedBy = null,
            decidedAt = null,
            rowVersion = 0,
        )

    private companion object {
        const val PACK_CODE = "XO-TEST-PACK"
        val FROM: LocalDate = LocalDate.of(2053, 1, 1)
    }
}

/** Keeps every audit row in memory, in the order the writer emitted it. */
private class CapturingAuditEventRepository : AuditEventRepository {
    val events = mutableListOf<AuditEvent>()

    override fun save(event: AuditEvent) {
        events.add(event)
    }
}
